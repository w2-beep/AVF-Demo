package com.example.audio_video_framework_demo.studio.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import com.example.audio_video_framework_demo.studio.model.EditClip

/**
 * Seam for clip thumbnails. The backend filmstrip extractor is NOT built yet, so
 * v1 ships [PlaceholderThumbnails] — the Timeline draws a coloured filmstrip
 * placeholder whenever [thumbnailAt] returns null. When the native/host
 * extractor lands, drop in a real implementation; no Timeline change needed.
 */
interface ThumbnailProvider {
    fun thumbnailAt(clip: EditClip, atSourceUs: Long): ImageBitmap?
}

/** UI-only default: never returns a bitmap, so the Timeline paints a placeholder. */
object PlaceholderThumbnails : ThumbnailProvider {
    override fun thumbnailAt(clip: EditClip, atSourceUs: Long): ImageBitmap? = null
}

/** Deterministic placeholder tint per clip so neighbouring blocks read distinctly. */
fun placeholderTint(clipId: String): Color {
    val palette = listOf(
        Color(0xFF3A4A6B), Color(0xFF4B3A6B), Color(0xFF6B3A4A),
        Color(0xFF3A6B5A), Color(0xFF6B5A3A), Color(0xFF3A5A6B),
    )
    val idx = (clipId.hashCode() and 0x7FFFFFFF) % palette.size
    return palette[idx]
}
