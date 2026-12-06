package com.nullsec.opticore.core

import java.io.File

/** 内置胶片/风格预设。索引与 native 侧 preset_params() 一一对应。 */
data class Preset(val id: Int, val label: String, val code: String)

object Presets {
    val all = listOf(
        Preset(0, "中性", "NEUTRAL"),
        Preset(1, "波特拉 400", "PORTRA"),
        Preset(2, "超级维纳斯", "SUPERIA"),
        Preset(3, "黑白 ACROS", "ACROS"),
        Preset(4, "电影青橙", "CINE"),
        Preset(5, "褪色", "FADE"),
        Preset(6, "浓郁", "VIVID"),
        Preset(7, "夜色", "NIGHT"),
        Preset(8, "人像", "PORTRAIT"),
        Preset(9, "静物", "OBJECT"),
        Preset(10, "雾光灰", "MIST"),
        Preset(11, "冷调都市", "URBAN"),
        Preset(12, "暖阳胶片", "SUNLIT")
    )

    private val cache = HashMap<Int, FloatArray>()

    /** 33³ LUT，约 430 KB，只烘焙一次。 */
    fun lutFor(id: Int): FloatArray =
        cache.getOrPut(id) { Native.bakePreset(id, 33) }

    fun labelOf(id: Int): String = all.firstOrNull { it.id == id }?.label ?: "自定义"
}

/**
 * .cube 解析。支持大小 2..64、LUT_3D_SIZE 与 DOMAIN_MIN/MAX 规范写法。
 * 解析失败返回 null，UI 侧提示文件不合法。
 */
object CubeLut {
    fun load(file: File): FloatArray? = runCatching {
        var size = 0
        var count = 0
        val values = ArrayList<Float>(33 * 33 * 33 * 3)
        file.forEachLine { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() || line.startsWith("#") -> Unit
                line.startsWith("TITLE") -> Unit
                line.startsWith("LUT_3D_SIZE") -> {
                    size = line.split("\\s+".toRegex())[1].toInt()
                }
                line.startsWith("LUT_1D_SIZE") -> throw IllegalArgumentException("不支持 1D LUT")
                line.startsWith("DOMAIN_MIN") || line.startsWith("DOMAIN_MAX") -> {
                    val p = line.split("\\s+".toRegex())
                    if (p.size >= 4) {
                        val lo = p[1].toFloat(); val hi = p[4.coerceAtMost(p.size - 1)].toFloat()
                        if (lo != 0f || hi != 1f) throw IllegalArgumentException("仅支持 0..1 域")
                    }
                }
                else -> {
                    val p = line.split("\\s+".toRegex())
                    if (p.size >= 3) {
                        values.add(p[0].toFloat()); values.add(p[1].toFloat()); values.add(p[2].toFloat())
                        count++
                    }
                }
            }
        }
        require(size >= 2 && size <= 64) { "LUT_3D_SIZE 非法" }
        require(count == size * size * size) { "数据量与 LUT_3D_SIZE 不符" }
        FloatArray(values.size) { values[it] }
    }.getOrNull()
}