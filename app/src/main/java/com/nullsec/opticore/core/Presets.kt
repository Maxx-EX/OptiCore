package com.nullsec.opticore.core

import java.io.File

/** 内置胶片/风格预设。索引与 native 侧 preset_params() 一一对应。 */
data class Preset(val id: Int, val label: String, val code: String)

object Presets {
    val all = listOf(
        Preset(0, "中性", "NEUTRAL"),
        Preset(13, "日出", "SUNRISE"),
        Preset(14, "日落", "SUNSET"),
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
        Preset(12, "暖阳胶片", "SUNLIT"),
        Preset(15, "雨天", "RAIN")
    )

    private val cache = HashMap<Int, FloatArray>()

    /** 33³ LUT，约 430 KB，只烘焙一次。 */
    fun lutFor(id: Int): FloatArray =
        cache.getOrPut(id) { Native.bakePreset(id, 33) }

    fun labelOf(id: Int): String = all.firstOrNull { it.id == id }?.label ?: "自定义"

    /**
     * 场景预设的"专属配置"：不止一条 LUT，还带一组与之配套的成片参数。
     * 金色时刻的片子好看不好看，一半在色，一半在影调——暗部提一点、饱和度收一点，
     * 天空才不会烧穿，地面也不会黑成一块。
     */
    data class Tune(
        val sat: Float,
        val con: Float,
        val temp: Float,
        val vig: Float,
        val shadow: Float,
        val denoise: Float,
        val sharpen: Float
    )

    fun tuneOf(id: Int): Tune? = when (id) {
        13 -> Tune(1.07f, 0.04f, 0.05f, 0.10f, 0.12f, 0.28f, 0.62f)  // 日出：柔、空气感
        14 -> Tune(1.13f, 0.09f, 0.09f, 0.17f, 0.07f, 0.30f, 0.58f)  // 日落：浓、冷暖分离
        else -> null
    }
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