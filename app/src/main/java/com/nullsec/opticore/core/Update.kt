package com.nullsec.opticore.core

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

/**
 * 版本自检 + 下载。
 *
 * 版本信息放在自己站点根目录的 version.json，不走任何第三方接口：
 * 一次 GET、一份 JSON，服务器压力最小，解析也不用上 Gson。
 */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sizeBytes: Long,
    val notes: List<String>,
    val date: String
)

object UpdateClient {

    /** 依次尝试：站点 → 镜像站 raw → 主仓 raw。前一个挂了就换下一个。 */
    private val mirrors = listOf(
        "https://maxx-ex.github.io/opticore-site/version.json",
        "https://raw.githubusercontent.com/Maxx-EX/opticore-site/master/version.json",
        "https://raw.githubusercontent.com/Maxx-EX/OptiCore/master/docs/version.json"
    )

    fun fetch(): UpdateInfo? {
        for (url in mirrors) {
            val body = getText(url) ?: continue
            try {
                val o = JSONObject(body)
                val code = o.optInt("versionCode", 0)
                val apk = o.optString("apk", "")
                // 1.36.0 那次线上 version.json 里 apk 字段还留着占位符，App 照样弹了更新框，
                // 点下载才失败在 URL 解析上——用户看到的就是"远程更新不动"。
                // 这里先把非 http 的地址挡掉，宁可当作这一面不可用。
                if (code <= 0 || !apk.startsWith("http")) continue
                val notes = ArrayList<String>()
                val arr = o.optJSONArray("notes")
                if (arr != null) for (i in 0 until arr.length()) notes.add(arr.optString(i))
                return UpdateInfo(
                    code,
                    o.optString("versionName", code.toString()),
                    apk,
                    o.optLong("sizeBytes", o.optLong("size", 0L)),
                    notes,
                    o.optString("date", "")
                )
            } catch (e: Throwable) {
                // 这一面解析不了就试下一面
            }
        }
        return null
    }

    private fun getText(url: String): String? = try {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 8000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            if (c.responseCode in 200..299) c.inputStream.bufferedReader().use { it.readText() }
            else null
        } finally {
            c.disconnect()
        }
    } catch (e: Throwable) {
        null
    }
}

object UpdateStore {
    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("opticore_update", Context.MODE_PRIVATE)

    /** 被忽略的版本号。只有更新的版本才会再弹，同一版永不重复打扰。 */
    fun ignoredCode(ctx: Context): Int = sp(ctx).getInt("ignored_code", 0)

    fun ignore(ctx: Context, code: Int) {
        sp(ctx).edit().putInt("ignored_code", code).apply()
    }

    fun clearIgnore(ctx: Context) {
        sp(ctx).edit().remove("ignored_code").apply()
    }

    fun lastCheck(ctx: Context): Long = sp(ctx).getLong("last_check", 0L)

    fun markChecked(ctx: Context) {
        sp(ctx).edit().putLong("last_check", System.currentTimeMillis()).apply()
    }
}

/**
 * 多连接分段下载。
 *
 * 单个连接跑满一条 TCP，瓶颈常常是单流限速而不是带宽；把文件切成几段并发拉，
 * 移动网络上通常能快两三倍。服务器不支持 Range 就老实退成单流，不硬来。
 */
object FastDownload {

    class Meter {
        val done = AtomicLong(0)
        @Volatile var total = 0L
    }

    fun download(url: String, dst: File, meter: Meter, lanes: Int = 3): Boolean {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                instanceFollowRedirects = true
                setRequestProperty("Accept-Encoding", "identity")
            }
            val code = conn.responseCode
            if (code !in 200..299) return false
            val len = conn.contentLengthLong
            val ranged = conn.headerFields["Accept-Ranges"]?.any { it.contains("bytes", true) } == true
            conn.disconnect()

            if (len <= 0 || !ranged || len < 1_500_000L) {
                return single(url, dst, meter)
            }
            meter.total = len
            dst.parentFile?.mkdirs()
            RandomAccessFile(dst, "rw").use { it.setLength(len) }

            val parts = lanes.coerceAtMost(4)
            val chunk = len / parts
            val threads = ArrayList<Thread>()
            val failed = java.util.concurrent.atomic.AtomicBoolean(false)

            for (i in 0 until parts) {
                val start = i * chunk
                val end = if (i == parts - 1) len - 1 else (start + chunk - 1)
                val t = Thread {
                    var attempt = 0
                    while (attempt < 2) {
                        try {
                            fetchRange(url, dst, start, end, meter)
                            return@Thread
                        } catch (e: Throwable) {
                            attempt++
                        }
                    }
                    failed.set(true)
                }
                threads.add(t)
                t.start()
            }
            threads.forEach { it.join() }
            return !failed.get() && dst.length() == len
        } catch (e: Throwable) {
            return false
        } finally {
            try { conn?.disconnect() } catch (e: Throwable) { }
        }
    }

    private fun single(url: String, dst: File, meter: Meter): Boolean {
        dst.parentFile?.mkdirs()
        return try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("Accept-Encoding", "identity")
            }
            val len = c.contentLengthLong
            if (len > 0) meter.total = len
            c.inputStream.use { input ->
                dst.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        meter.done.addAndGet(n.toLong())
                    }
                }
            }
            c.disconnect()
            true
        } catch (e: Throwable) {
            false
        }
    }

    private fun fetchRange(url: String, dst: File, start: Long, end: Long, meter: Meter) {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("Range", "bytes=$start-$end")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            if (c.responseCode != 206 && c.responseCode != 200) throw IllegalStateException("range ${c.responseCode}")
            RandomAccessFile(dst, "rw").use { raf ->
                raf.seek(start)
                c.inputStream.use { input ->
                    val buf = ByteArray(192 * 1024)
                    var pos = start
                    while (pos <= end) {
                        val want = minOf(buf.size.toLong(), end - pos + 1).toInt()
                        val n = input.read(buf, 0, want)
                        if (n <= 0) break
                        raf.write(buf, 0, n)
                        pos += n
                        meter.done.addAndGet(n.toLong())
                    }
                    if (pos <= end) throw IllegalStateException("short read")
                }
            }
        } finally {
            c.disconnect()
        }
    }
}

/**
 * 把缓存目录里的 apk 通过 content:// 交出去。
 * Android 7 以后 file:// 一律 FileUriExposedException，系统安装器只认 content。
 */
class ApkProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        val f = File(ctx.cacheDir, name)
        if (!f.exists()) return null
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri, projection: Array<String>?, selection: String?,
        selectionArgs: Array<String>?, sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        val f = File(ctx.cacheDir, name)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = arrayOfNulls<Any>(cols.size)
        for (i in cols.indices) {
            row[i] = when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> name
                OpenableColumns.SIZE -> f.length()
                else -> null
            }
        }
        return MatrixCursor(cols).apply { addRow(row) }
    }

    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?
    ): Int = 0

    companion object {
        fun uriFor(pkg: String, file: File): Uri =
            Uri.parse("content://$pkg.apk/${file.name}")
    }
}