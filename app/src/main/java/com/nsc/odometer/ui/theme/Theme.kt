package com.nsc.odometer.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val AppBackground = Color(0xFF0B1220)
val AppSurface = Color(0xFF111C2E)
val AppAccent = Color(0xFF4ADE80)
val AppTextPrimary = Color(0xFFE2E8F0)
val AppTextSecondary = Color(0xFF94A3B8)

private val ColorScheme = darkColorScheme(
    primary = AppAccent,
    onPrimary = Color(0xFF06281A),
    secondary = Color(0xFF38BDF8),
    background = AppBackground,
    onBackground = AppTextPrimary,
    surface = AppSurface,
    onSurface = AppTextPrimary,
    surfaceVariant = Color(0xFF1E293B),
    onSurfaceVariant = AppTextSecondary,
    error = Color(0xFFF87171),
)

@Composable
fun OdometerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = ColorScheme, content = content)
}
