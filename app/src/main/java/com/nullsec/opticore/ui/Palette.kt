package com.nullsec.opticore.ui

/**
 * OptiCore 光学核心 — 外观色板。
 *
 * 深色是相机的默认语言（取景优先、界面退后），浅色给白天强光下看不清屏幕的场合。
 * 两套不是简单反色：浅色下主色改用更深的青，白底上才有对比度；分割线用极淡的灰，
 * 托盘靠一层描边和背景分开，不堆阴影——相机界面里阴影会很脏。
 */
class Pal(
    val bg: Int,
    val surface: Int,
    val surfacePlus: Int,
    val dockA: Int,
    val stroke: Int,
    val divider: Int,
    val text: Int,
    val textDim: Int,
    val textSoft: Int,
    val chip: Int,
    val chipStrong: Int,
    val accent: Int,
    val accentSoft: Int,
    val accentLine: Int,
    val arcBg: Int,
    val danger: Int,
    val isDark: Boolean
)

object Look {

    @Volatile
    var dark: Boolean = true

    val darkPal = Pal(
        bg = 0xFF000000.toInt(),
        surface = 0xFF0B0B0B.toInt(),
        surfacePlus = 0xFF0E0E0E.toInt(),
        dockA = 0xCC0B0B0B.toInt(),
        stroke = 0x26FFFFFF,
        divider = 0x1FFFFFFF,
        text = 0xFFEDEDED.toInt(),
        textDim = 0xFFB0B0B0.toInt(),
        textSoft = 0xFF8A9490.toInt(),
        chip = 0x2EFFFFFF,
        chipStrong = 0xFF242424.toInt(),
        accent = 0xFF00E5FF.toInt(),
        accentSoft = 0x2600E5FF,
        accentLine = 0x3400E5FF,
        arcBg = 0xD60A0A0A.toInt(),
        danger = 0xFFFF5A5A.toInt(),
        isDark = true
    )

    val lightPal = Pal(
        bg = 0xFFF2F3F5.toInt(),
        surface = 0xFFFFFFFF.toInt(),
        surfacePlus = 0xFFFAFBFC.toInt(),
        dockA = 0xE6FFFFFF.toInt(),
        stroke = 0xFFDCE0E3.toInt(),
        divider = 0x14000000,
        text = 0xFF14181A.toInt(),
        textDim = 0xFF5B6469.toInt(),
        textSoft = 0xFF7C868B.toInt(),
        chip = 0xFFEDEFF1.toInt(),
        chipStrong = 0xFFE4E7EA.toInt(),
        accent = 0xFF008395.toInt(),
        accentSoft = 0x1F008395,
        accentLine = 0x29008395,
        arcBg = 0xF2FFFFFF.toInt(),
        danger = 0xFFC8342B.toInt(),
        isDark = false
    )

    val p: Pal
        get() = if (dark) darkPal else lightPal
}