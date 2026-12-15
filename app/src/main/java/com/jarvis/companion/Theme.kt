package com.jarvis.companion

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * 자비스 색감.
 * 차가운 회색·보라 대신 따뜻한 크림과 코랄·테라코타·앰버, 그리고 진한 커피색 글씨로.
 */
private val WarmCream = Color(0xFFFFF8F0)
private val WarmIvory = Color(0xFFFDF4E7)
private val WarmSand = Color(0xFFF6E7D2)
private val WarmPeach = Color(0xFFFBE3D0)
private val WarmHoney = Color(0xFFFBE7C6)
private val Terracotta = Color(0xFFE07A5F)
private val Amber = Color(0xFFF4A261)
private val AmberDeep = Color(0xFFD97706)
private val CoffeeText = Color(0xFF2C221E)
private val CoffeeSoft = Color(0xFF6B5850)
private val WarmOutline = Color(0xFFD8BFA5)

private val WarmLightColors = lightColorScheme(
    primary = Terracotta,
    onPrimary = Color.White,
    primaryContainer = WarmPeach,
    onPrimaryContainer = CoffeeText,
    secondary = Amber,
    onSecondary = CoffeeText,
    secondaryContainer = WarmSand,
    onSecondaryContainer = CoffeeText,
    tertiary = AmberDeep,
    onTertiary = Color.White,
    tertiaryContainer = WarmHoney,
    onTertiaryContainer = CoffeeText,
    background = WarmCream,
    onBackground = CoffeeText,
    surface = WarmIvory,
    onSurface = CoffeeText,
    surfaceVariant = WarmSand,
    onSurfaceVariant = CoffeeSoft,
    surfaceContainer = WarmIvory,
    surfaceContainerHigh = WarmSand,
    surfaceContainerLow = WarmCream,
    outline = WarmOutline,
    outlineVariant = Color(0xFFE9D6C0),
    error = Color(0xFFB3261E),
    onError = Color.White
)

private val WarmDarkColors = darkColorScheme(
    primary = Amber,
    onPrimary = CoffeeText,
    primaryContainer = Color(0xFF5A3A2E),
    onPrimaryContainer = Color(0xFFF6DCC8),
    secondary = Terracotta,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF4A322A),
    onSecondaryContainer = Color(0xFFF7DCCF),
    tertiary = AmberDeep,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFF4A3A18),
    onTertiaryContainer = Color(0xFFFCE8BE),
    background = Color(0xFF1E1714),
    onBackground = Color(0xFFF3E3D6),
    surface = Color(0xFF241B17),
    onSurface = Color(0xFFF3E3D6),
    surfaceVariant = Color(0xFF3A2C25),
    onSurfaceVariant = Color(0xFFD9C3B3),
    outline = Color(0xFF8A6F5E),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410)
)

@Composable
fun JarvisTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) WarmDarkColors else WarmLightColors,
        typography = Typography(),
        content = content
    )
}
