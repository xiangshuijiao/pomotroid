package com.splode.pomotroid.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

val LocalThemeColors = staticCompositionLocalOf { Themes.Dark.colors }

/** 当前主题配色，供各界面读取。 */
val themeColors: ThemeColors
    @Composable get() = LocalThemeColors.current

@Composable
fun PomotroidTheme(
    spec: PomotroidThemeSpec? = null,
    content: @Composable () -> Unit,
) {
    val resolved = spec ?: if (isSystemInDarkTheme()) Themes.Dark else Themes.Light
    val c = resolved.colors

    val scheme = if (c.isDark) {
        darkColorScheme(
            primary = c.focusRound,
            onPrimary = Color.White,
            background = c.background,
            onBackground = c.foreground,
            surface = c.background,
            onSurface = c.foreground,
            secondary = c.shortRound,
            tertiary = c.longRound,
        )
    } else {
        lightColorScheme(
            primary = c.focusRound,
            onPrimary = Color.White,
            background = c.background,
            onBackground = c.foreground,
            surface = c.background,
            onSurface = c.foreground,
            secondary = c.shortRound,
            tertiary = c.longRound,
        )
    }

    CompositionLocalProvider(LocalThemeColors provides c) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
