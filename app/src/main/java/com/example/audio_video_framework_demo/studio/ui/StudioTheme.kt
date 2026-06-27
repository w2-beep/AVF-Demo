package com.example.audio_video_framework_demo.studio.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 剪映-style immersive dark palette (ui-ux-pro-max: dark editor, ≥4.5:1 text). */
object StudioColors {
    val Background = Color(0xFF0E0E10)
    val Surface = Color(0xFF1A1A1D)
    val SurfaceVariant = Color(0xFF26262B)
    val Accent = Color(0xFF4D8DFF)
    val OnSurface = Color(0xFFF2F2F5)
    val OnSurfaceMuted = Color(0xFF9A9AA5)
    val TrackVideo = Color(0xFF2E3A59)
    val TrackText = Color(0xFF4A3A2E)
    val TrackAudio = Color(0xFF2E4A3A)
    val Playhead = Color(0xFFFF5A5A)
    val SelectionBorder = Color(0xFFFFFFFF)
    val Danger = Color(0xFFFF5A5A)
}

private val StudioDarkColors = darkColorScheme(
    primary = StudioColors.Accent,
    onPrimary = Color.White,
    background = StudioColors.Background,
    onBackground = StudioColors.OnSurface,
    surface = StudioColors.Surface,
    onSurface = StudioColors.OnSurface,
    surfaceVariant = StudioColors.SurfaceVariant,
    onSurfaceVariant = StudioColors.OnSurfaceMuted,
)

@Composable
fun StudioTheme(content: @Composable () -> Unit) {
    @Suppress("UNUSED_EXPRESSION") isSystemInDarkTheme()
    MaterialTheme(colorScheme = StudioDarkColors, content = content)
}
