package io.github.hyperantipeep.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import io.github.hyperantipeep.config.AccentColorOption
import io.github.hyperantipeep.config.ThemeMode
import io.github.hyperantipeep.config.UiAppearanceSnapshot
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
import top.yukonga.miuix.kmp.theme.darkColorScheme as miuixDarkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme as miuixLightColorScheme

val LocalUiAppearance = compositionLocalOf { UiAppearanceSnapshot() }
val LocalIsDarkUi = compositionLocalOf { false }
val LocalGlassBackdrop = compositionLocalOf<LayerBackdrop?> { null }

@Composable
fun resolveIsDarkTheme(themeMode: ThemeMode): Boolean {
    return when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
}

@Composable
fun HyperAntiPeepTheme(
    appearance: UiAppearanceSnapshot = UiAppearanceSnapshot(),
    content: @Composable () -> Unit,
) {
    val isDark = resolveIsDarkTheme(appearance.themeMode)
    val accent = appearance.accentColor
    val keyColor = remember(accent) {
        accent.seedColorArgb?.let { Color(it) }
    }

    val darkColors = remember(appearance.pureBlackDark) {
        if (appearance.pureBlackDark) {
            miuixDarkColorScheme(
                surface = Color(0xFF000000),
                background = Color(0xFF000000),
                surfaceContainer = Color(0xFF1A1A1C),
                surfaceContainerHigh = Color(0xFF242427),
                surfaceContainerHighest = Color(0xFF2E2E32),
            )
        } else {
            miuixDarkColorScheme(
                surface = Color(0xFF0F1115),
                background = Color(0xFF0F1115),
                surfaceContainer = Color(0xFF1A1D24),
                surfaceContainerHigh = Color(0xFF232731),
                surfaceContainerHighest = Color(0xFF2C313E),
            )
        }
    }
    val lightColors = remember { miuixLightColorScheme() }

    val colorSchemeMode = remember(appearance.themeMode, accent) {
        when {
            accent == AccentColorOption.HYPER_BLUE -> when (appearance.themeMode) {
                ThemeMode.SYSTEM -> ColorSchemeMode.System
                ThemeMode.LIGHT -> ColorSchemeMode.Light
                ThemeMode.DARK -> ColorSchemeMode.Dark
            }
            else -> when (appearance.themeMode) {
                ThemeMode.SYSTEM -> ColorSchemeMode.MonetSystem
                ThemeMode.LIGHT -> ColorSchemeMode.MonetLight
                ThemeMode.DARK -> ColorSchemeMode.MonetDark
            }
        }
    }

    val controller = remember(colorSchemeMode, keyColor, isDark, darkColors, lightColors) {
        ThemeController(
            colorSchemeMode = colorSchemeMode,
            lightColors = lightColors,
            darkColors = darkColors,
            keyColor = keyColor,
            colorSpec = ThemeColorSpec.Spec2025,
            paletteStyle = ThemePaletteStyle.TonalSpot,
            isDark = isDark,
        )
    }

    CompositionLocalProvider(
        LocalUiAppearance provides appearance,
        LocalIsDarkUi provides isDark,
        LocalSquircleEnabled provides appearance.enableSquircle,
    ) {
        MiuixTheme(
            controller = controller,
            content = content,
        )
    }
}
