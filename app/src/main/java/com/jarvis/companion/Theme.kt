package com.jarvis.companion

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * 0.4.0 자비스 색감 — 아이언맨 HUD.
 * 깊은 밤하늘 남색 바탕 위에 아크 리액터 하늘색 빛, 포인트는 스타크 골드와 아이언맨 레드.
 * 폰이 라이트 모드여도 늘 이 어두운 HUD로 보인다(자비스다운 고급스러움).
 */
object Stark {
    val Night = Color(0xFF04070D)
    val Deep = Color(0xFF0A111D)
    val Panel = Color(0xFF0F1A2B)
    val PanelHigh = Color(0xFF15243A)
    val Line = Color(0xFF1F3550)
    val Arc = Color(0xFF5CE1FF)
    val ArcSoft = Color(0xFF2A9CC4)
    val ArcCore = Color(0xFFE8FBFF)
    val Gold = Color(0xFFE8B95A)
    val Red = Color(0xFFD8383A)
    val Text = Color(0xFFE7F3FF)
    val TextDim = Color(0xFF8DA6C0)
    val Off = Color(0xFF3A4A60)
}

private val StarkColors = darkColorScheme(
    primary = Stark.Arc,
    onPrimary = Stark.Night,
    primaryContainer = Color(0xFF0E3B52),
    onPrimaryContainer = Stark.ArcCore,
    secondary = Stark.Gold,
    onSecondary = Stark.Night,
    secondaryContainer = Color(0xFF3A2C10),
    onSecondaryContainer = Color(0xFFFBE7BE),
    tertiary = Stark.Red,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFF4A1416),
    onTertiaryContainer = Color(0xFFFFDAD6),
    background = Stark.Night,
    onBackground = Stark.Text,
    surface = Stark.Deep,
    onSurface = Stark.Text,
    surfaceVariant = Stark.Panel,
    onSurfaceVariant = Stark.TextDim,
    surfaceContainerLowest = Stark.Night,
    surfaceContainerLow = Stark.Deep,
    surfaceContainer = Stark.Panel,
    surfaceContainerHigh = Stark.PanelHigh,
    surfaceContainerHighest = Color(0xFF1B2D47),
    outline = Stark.Line,
    outlineVariant = Color(0xFF172A42),
    error = Color(0xFFFF8A80),
    onError = Stark.Night
)

@Composable
fun JarvisTheme(
    @Suppress("UNUSED_PARAMETER") darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = StarkColors,
        typography = Typography(),
        content = content
    )
}
