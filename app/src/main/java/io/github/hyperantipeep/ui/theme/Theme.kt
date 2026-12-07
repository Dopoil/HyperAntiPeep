package io.github.hyperantipeep.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val HyperBlueLight = lightColorScheme(
    primary = Color(0xFF0D6EFD),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD9E8FF),
    onPrimaryContainer = Color(0xFF001C3B),
    secondary = Color(0xFF4F6078),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD6E4F7),
    onSecondaryContainer = Color(0xFF0C1D32),
    tertiary = Color(0xFF0E7C66),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFC4F3E5),
    onTertiaryContainer = Color(0xFF00211A),
    background = Color(0xFFF6F8FC),
    onBackground = Color(0xFF151B26),
    surface = Color(0xFFF6F8FC),
    onSurface = Color(0xFF151B26),
    surfaceVariant = Color(0xFFE3E9F3),
    onSurfaceVariant = Color(0xFF455061),
    outline = Color(0xFF748094),
    outlineVariant = Color(0xFFC9D2E0),
)

private val HyperBlueDark = darkColorScheme(
    primary = Color(0xFF8AB8FF),
    onPrimary = Color(0xFF002F65),
    primaryContainer = Color(0xFF00458F),
    onPrimaryContainer = Color(0xFFD9E8FF),
    secondary = Color(0xFFB8C8E0),
    onSecondary = Color(0xFF223248),
    secondaryContainer = Color(0xFF384860),
    onSecondaryContainer = Color(0xFFD6E4F7),
    tertiary = Color(0xFF7AD9C2),
    onTertiary = Color(0xFF00382C),
    tertiaryContainer = Color(0xFF005141),
    onTertiaryContainer = Color(0xFFC4F3E5),
    background = Color(0xFF0E131B),
    onBackground = Color(0xFFE3E8F2),
    surface = Color(0xFF0E131B),
    onSurface = Color(0xFFE3E8F2),
    surfaceVariant = Color(0xFF1E2633),
    onSurfaceVariant = Color(0xFFB3BECE),
    outline = Color(0xFF7E8A9E),
    outlineVariant = Color(0xFF313B4C),
)

@Composable
fun HyperAntiPeepTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> HyperBlueDark
        else -> HyperBlueLight
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
