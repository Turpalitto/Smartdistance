package com.remotedroid.ui

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

internal val Ink = Color(0xFF112944)
internal val Mint = Color(0xFF61F1CC)
private val Dark = darkColorScheme(
    primary = Mint, onPrimary = Color(0xFF072D2A), primaryContainer = Color(0xFF154C49), onPrimaryContainer = Mint,
    secondary = Color(0xFF9EBFFF), secondaryContainer = Color(0xFF233F61), onSecondaryContainer = Color(0xFFDBEAFF),
    tertiaryContainer = Color(0xFF153C3D), onTertiaryContainer = Color(0xFFCBFFF2),
    background = Color(0xFF09131F), onBackground = Color(0xFFF0F5FC),
    surface = Color(0xFF122235), onSurface = Color(0xFFF0F5FC),
    surfaceVariant = Color(0xFF1F334C), onSurfaceVariant = Color(0xFFB4C3D8),
    surfaceContainer = Color(0xFF16283D), surfaceContainerHigh = Color(0xFF1A2F46),
    surfaceContainerHighest = Color(0xFF1C3047), outline = Color(0xFF8299B0), outlineVariant = Color(0xFF30445B)
)
private val Light = lightColorScheme(
    primary = Color(0xFF006958), onPrimary = Color.White, primaryContainer = Color(0xFFCEF6E9), onPrimaryContainer = Color(0xFF074D41),
    secondary = Color(0xFF294F89), secondaryContainer = Color(0xFFDFEBFF), onSecondaryContainer = Ink,
    tertiaryContainer = Color(0xFFDCF6F0), onTertiaryContainer = Color(0xFF093E39),
    background = Color(0xFFF1F5F9), onBackground = Ink, surface = Color.White, onSurface = Ink,
    surfaceVariant = Color(0xFFE0E9F1), onSurfaceVariant = Color(0xFF4F647A),
    surfaceContainer = Color(0xFFF7FAFE), surfaceContainerHigh = Color.White, surfaceContainerHighest = Color.White,
    outline = Color(0xFF728399), outlineVariant = Color(0xFFD8E1EB)
)

@Composable
fun RemoteDroidTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) Dark else Light
    val view = LocalView.current
    if (!view.isInEditMode) SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        window.statusBarColor = scheme.background.toArgb()
        window.navigationBarColor = scheme.background.toArgb()
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    MaterialTheme(colorScheme = scheme, shapes = Shapes(
        small = RoundedCornerShape(14.dp), medium = RoundedCornerShape(20.dp),
        large = RoundedCornerShape(24.dp), extraLarge = RoundedCornerShape(28.dp)
    ), content = content)
}
