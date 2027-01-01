package com.y30.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color

// 备用「Custom」配色（Android 12 以下不支持动态取色时使用）。
// 所有 UI 一律通过 ColorScheme 的角色名引用，禁止写死颜色值。

private val LightCustom = lightColorScheme(
    primary = Color(0xFF3757BA),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE0E0FC),
    onPrimaryContainer = Color(0xFF051944),
    secondary = Color(0xFF144A8E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0E0FE),
    onSecondaryContainer = Color(0xFF151935),
    tertiary = Color(0xFF6E334E),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E7),
    onTertiaryContainer = Color(0xFF3C0322),
    surface = Color(0xFFF9F9FF),
    onSurface = Color(0xFF1B1B1F),
    onSurfaceVariant = Color(0xFF464651),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFFF3F3F9),
    surfaceContainer = Color(0xFFEDEDF3),
    surfaceContainerHigh = Color(0xFFE8E8ED),
    surfaceContainerHighest = Color(0xFFE2E2E8),
    outline = Color(0xFF767682),
    outlineVariant = Color(0xFFC6C5D2),
    inverseSurface = Color(0xFF303034),
    inverseOnSurface = Color(0xFFF0F0F6),
    inversePrimary = Color(0xFFC0C2FD),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    surfaceTint = Color(0xFF3757BA)
)

private val DarkCustom = darkColorScheme(
    primary = Color(0xFFC0C2FD),
    onPrimary = Color(0xFF042C71),
    primaryContainer = Color(0xFF04409F),
    onPrimaryContainer = Color(0xFFE0E0FC),
    secondary = Color(0xFFB9C7FF),
    onSecondary = Color(0xFF02243F),
    secondaryContainer = Color(0xFF424463),
    onSecondaryContainer = Color(0xFFE0E0FE),
    tertiary = Color(0xFFFFB0CC),
    onTertiary = Color(0xFF5E0F35),
    tertiaryContainer = Color(0xFF6E334E),
    onTertiaryContainer = Color(0xFFFFD8E7),
    surface = Color(0xFF131317),
    onSurface = Color(0xFFE2E2E8),
    onSurfaceVariant = Color(0xFFC6C5D2),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF1B1B1F),
    surfaceContainer = Color(0xFF1F1F23),
    surfaceContainerHigh = Color(0xFF2A2A2E),
    surfaceContainerHighest = Color(0xFF343439),
    outline = Color(0xFF90909C),
    outlineVariant = Color(0xFF464651),
    inverseSurface = Color(0xFFE2E2E8),
    inverseOnSurface = Color(0xFF303034),
    inversePrimary = Color(0xFF3757BA),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
    surfaceTint = Color(0xFFC0C2FD)
)

val LightColorScheme: ColorScheme get() = LightCustom
val DarkColorScheme: ColorScheme get() = DarkCustom