package com.example.audio_video_framework_demo.studio

import com.example.audio_video_framework_demo.studio.model.CanvasRatio
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.EditProject
import com.example.audio_video_framework_demo.studio.model.EditTrack
import com.example.audio_video_framework_demo.studio.model.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Host-testable Canvas Ratio (画布比例, CONTEXT.md) sizing (feature-workflow §2):
 * locks the "longer edge = 1280, even dims" rule, the default-preserving 9:16, the
 * content-derived 原始, and the active-chip matching.
 */
class CanvasRatioTest {

    @Test
    fun default_9_16_is_720x1280() {
        assertEquals(720 to 1280, CanvasRatio.sizeOf(CanvasRatio.R9_16))
        // The engine default project is exactly this.
        assertEquals(EditProject().projectWidth to EditProject().projectHeight, 720 to 1280)
    }

    @Test
    fun fixed_ratios_fix_the_longer_edge_at_1280() {
        assertEquals(1280 to 720, CanvasRatio.sizeOf(CanvasRatio.R16_9))
        assertEquals(1280 to 1280, CanvasRatio.sizeOf(CanvasRatio.R1_1))
        assertEquals(1280 to 960, CanvasRatio.sizeOf(CanvasRatio.R4_3))
        assertEquals(960 to 1280, CanvasRatio.sizeOf(CanvasRatio.R3_4))
    }

    @Test
    fun dims_are_even_for_h264() {
        val (w, h) = CanvasRatio.sizeOf(CanvasRatio.R2_35_1)
        assertEquals(1280, w)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2) // 1280*100/235 = 544 (even), not the odd 545
        assertEquals(544, h)
    }

    @Test
    fun original_uses_main_first_clip_aspect_normalized() {
        val p = projectWithFirstSource(1920, 1080)
        assertEquals(1280 to 720, CanvasRatio.originalSize(p))
    }

    @Test
    fun original_is_null_when_source_dims_unknown() {
        assertNull(CanvasRatio.originalSize(projectWithFirstSource(0, 0)))
        assertNull(CanvasRatio.originalSize(EditProject())) // no clips
    }

    @Test
    fun active_chip_matches_dims_else_null() {
        assertEquals(CanvasRatio.R9_16, CanvasRatio.activeOf(720, 1280))
        assertEquals(CanvasRatio.R16_9, CanvasRatio.activeOf(1280, 720))
        assertNull(CanvasRatio.activeOf(1234, 567)) // a custom size matches nothing
    }

    @Test
    fun resolve_falls_back_to_current_when_original_unknown() {
        val unknown = projectWithFirstSource(0, 0)
        assertEquals(1000 to 500, CanvasRatio.resolve(CanvasRatio.ORIGINAL, unknown, 1000, 500))
        val known = projectWithFirstSource(1080, 1920)
        assertEquals(720 to 1280, CanvasRatio.resolve(CanvasRatio.ORIGINAL, known, 1000, 500))
        assertEquals(1280 to 720, CanvasRatio.resolve(CanvasRatio.R16_9, unknown, 1000, 500))
    }

    private fun projectWithFirstSource(w: Int, h: Int): EditProject {
        val clip = EditClip(
            id = "c0", sourceUri = "file://c0.mp4",
            sourceInUs = 0L, sourceOutUs = 5_000_000L, sourceDurationUs = 5_000_000L,
            sourceWidth = w, sourceHeight = h,
        )
        return EditProject(tracks = listOf(EditTrack("track-0", TrackKind.Video, listOf(clip))))
    }
}
