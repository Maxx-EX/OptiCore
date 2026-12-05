package com.nullsec.opticore.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 落盘：先写应用私有目录，再经 MediaStore 收进相机胶卷。 */
object Storage {

    fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun tempFile(ctx: Context, ext: String): File {
        val dir = File(ctx.cacheDir, "shot")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "OC_${stamp()}.$ext")
    }

    /** 录像进 Movies/OptiCore。MediaStore 的 Images 集合不吃 mp4。 */
    fun publishVideo(ctx: Context, src: File, displayName: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/OptiCore")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val uri: Uri? = runCatching { ctx.contentResolver.insert(collection, values) }.getOrNull()
        if (uri == null) return false
        return runCatching {
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            true
        }.getOrDefault(false)
    }

    fun publish(ctx: Context, src: File, displayName: String, mime: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/OptiCore")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri: Uri? = runCatching { ctx.contentResolver.insert(collection, values) }.getOrNull()
        if (uri == null) return false
        return runCatching {
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            true
        }.getOrDefault(false)
    }
}