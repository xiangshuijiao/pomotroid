package com.splode.pomotroid.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * 主题配色。字段与桌面版主题 JSON 的 `colors` 键一一对应，
 * 便于将来直接复用桌面版主题文件。
 */
data class ThemeColors(
    val background: Color,
    val foreground: Color,
    val focusRound: Color,
    val shortRound: Color,
    val longRound: Color,
    val heat0: Color,
    val heat1: Color,
    val heat2: Color,
    val heat3: Color,
    val isDark: Boolean,
)

data class PomotroidThemeSpec(
    val name: String,
    val colors: ThemeColors,
)

object Themes {

    val Light = PomotroidThemeSpec(
        name = "Pomotroid Light",
        colors = ThemeColors(
            background = Color(0xFFF7F5F2),
            foreground = Color(0xFF2B2B2B),
            focusRound = Color(0xFFE4573D),
            shortRound = Color(0xFF4A9E8F),
            longRound = Color(0xFF4A7BA8),
            heat0 = Color(0xFFEBEDF0),
            heat1 = Color(0xFFF5B7AC),
            heat2 = Color(0xFFEC7A63),
            heat3 = Color(0xFFC43D22),
            isDark = false,
        ),
    )

    val Dark = PomotroidThemeSpec(
        name = "Pomotroid",
        colors = ThemeColors(
            background = Color(0xFF1C1C1E),
            foreground = Color(0xFFEDEDED),
            focusRound = Color(0xFFE4573D),
            shortRound = Color(0xFF4A9E8F),
            longRound = Color(0xFF5B8FC7),
            heat0 = Color(0xFF2A2A2E),
            heat1 = Color(0xFF5C2A22),
            heat2 = Color(0xFF9E3B2A),
            heat3 = Color(0xFFE4573D),
            isDark = true,
        ),
    )

    val Nord = PomotroidThemeSpec(
        name = "Nord",
        colors = ThemeColors(
            background = Color(0xFF2E3440),
            foreground = Color(0xFFECEFF4),
            focusRound = Color(0xFFBF616A),
            shortRound = Color(0xFFA3BE8C),
            longRound = Color(0xFF81A1C1),
            heat0 = Color(0xFF3B4252),
            heat1 = Color(0xFF6E4A50),
            heat2 = Color(0xFF9A5560),
            heat3 = Color(0xFFBF616A),
            isDark = true,
        ),
    )

    val Gruvbox = PomotroidThemeSpec(
        name = "Gruvbox",
        colors = ThemeColors(
            background = Color(0xFF282828),
            foreground = Color(0xFFEBDBB2),
            focusRound = Color(0xFFFB4934),
            shortRound = Color(0xFFB8BB26),
            longRound = Color(0xFF83A598),
            heat0 = Color(0xFF3C3836),
            heat1 = Color(0xFF6B3A2E),
            heat2 = Color(0xFFB04A32),
            heat3 = Color(0xFFFB4934),
            isDark = true,
        ),
    )

    val SolarizedLight = PomotroidThemeSpec(
        name = "Solarized Light",
        colors = ThemeColors(
            background = Color(0xFFFDF6E3),
            foreground = Color(0xFF586E75),
            focusRound = Color(0xFFDC322F),
            shortRound = Color(0xFF859900),
            longRound = Color(0xFF268BD2),
            heat0 = Color(0xFFEEE8D5),
            heat1 = Color(0xFFF0B7A8),
            heat2 = Color(0xFFE0705C),
            heat3 = Color(0xFFDC322F),
            isDark = false,
        ),
    )

    val all = listOf(Light, Dark, Nord, Gruvbox, SolarizedLight)

    fun byName(name: String): PomotroidThemeSpec = all.firstOrNull { it.name == name } ?: Dark
}
