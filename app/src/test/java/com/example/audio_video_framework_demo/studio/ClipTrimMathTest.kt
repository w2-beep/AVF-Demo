package com.example.audio_video_framework_demo.studio

import com.example.audio_video_framework_demo.studio.model.ClipTrimMath
import com.example.audio_video_framework_demo.studio.model.EditClip
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Host-testable trim geometry (feature-workflow §2). Locks the 剪映 preview /
 * commit / clamp math that used to live inline in Timeline.kt — including the
 * regressions (弹回 / 冒) that the value type was extracted to prevent.
 *
 * Scale: [PX_PER_US] = 0.001 px/us, so 1000 px == 1_000_000 us (1 s) — every dx
 * below reads directly as seconds.
 */
class ClipTrimMathTest {

    private val pxPerUs = 0.001f
    private val sec = 1_000_000L
    private fun pxOf(us: Long) = us * pxPerUs // us -> drag px at this scale

    private fun media(
        inUs: Long = 0L, outUs: Long = -1L, durUs: Long = 10 * sec,
        startUs: Long = 0L, speed: Float = 1f,
    ) = EditClip(
        id = "m", sourceUri = "file://m.mp4",
        sourceInUs = inUs, sourceOutUs = outUs, sourceDurationUs = durUs,
        timelineStartUs = startUs, speed = speed,
    )

    private fun image(stillUs: Long = 4 * sec, startUs: Long = 1 * sec) = EditClip(
        id = "i", sourceUri = "", imageUri = "file://i.png",
        stillDurationUs = stillUs, timelineStartUs = startUs,
    )

    // --- media: right handle ---------------------------------------------------

    @Test
    fun media_right_shrink_moves_only_out_point() {
        val p = ClipTrimMath.preview(media(), dxPx = pxOf(-2 * sec), pxPerUs = pxPerUs, left = false)
        assertEquals(0L, p.startUs)
        assertEquals(0L, p.sourceInUs)
        assertEquals(8 * sec, p.sourceOutUs)
        assertEquals(ClipTrimMath.NONE, p.stillDurationUs)

        val c = ClipTrimMath.commit(media(), dxPx = pxOf(-2 * sec), pxPerUs = pxPerUs, left = false)
        assertEquals(ClipTrimMath.Commit.Trim(0L, 8 * sec), c)
    }

    /** Regression (弹回): after committing to 8 s, the NEXT drag must re-base off
     *  8 s (the committed clip), never spring back toward the 10 s source. */
    @Test
    fun media_right_second_drag_rebases_off_committed_length() {
        val committed = media(outUs = 8 * sec)
        val c = ClipTrimMath.commit(committed, dxPx = pxOf(-1 * sec), pxPerUs = pxPerUs, left = false)
        assertEquals(ClipTrimMath.Commit.Trim(0L, 7 * sec), c)
    }

    @Test
    fun media_right_min_clip_floor() {
        val c = ClipTrimMath.commit(media(), dxPx = pxOf(-20 * sec), pxPerUs = pxPerUs, left = false)
        assertEquals(ClipTrimMath.Commit.Trim(0L, ClipTrimMath.MIN_CLIP_US), c)
    }

    @Test
    fun media_right_speed_scales_source_delta() {
        // speed 2: 1 s of timeline drag == 2 s of source.
        val c = ClipTrimMath.commit(media(speed = 2f), dxPx = pxOf(-1 * sec), pxPerUs = pxPerUs, left = false)
        assertEquals(ClipTrimMath.Commit.Trim(0L, 8 * sec), c)
    }

    // --- media: left handle ----------------------------------------------------

    @Test
    fun media_left_moves_start_and_in_together() {
        val clip = media(inUs = 2 * sec, outUs = 8 * sec, startUs = 3 * sec)
        val p = ClipTrimMath.preview(clip, dxPx = pxOf(1 * sec), pxPerUs = pxPerUs, left = true)
        assertEquals(4 * sec, p.startUs)
        assertEquals(3 * sec, p.sourceInUs)
        assertEquals(8 * sec, p.sourceOutUs) // right edge pinned

        val c = ClipTrimMath.commit(clip, dxPx = pxOf(1 * sec), pxPerUs = pxPerUs, left = true)
        assertEquals(ClipTrimMath.Commit.Trim(3 * sec, 8 * sec), c)
    }

    // --- still (image/text) ----------------------------------------------------

    @Test
    fun still_left_moves_start_keeps_span() {
        val p = ClipTrimMath.preview(image(), dxPx = pxOf(1 * sec), pxPerUs = pxPerUs, left = true)
        assertEquals(2 * sec, p.startUs)
        assertEquals(3 * sec, p.stillDurationUs)
        assertEquals(ClipTrimMath.NONE, p.sourceOutUs)

        val c = ClipTrimMath.commit(image(), dxPx = pxOf(1 * sec), pxPerUs = pxPerUs, left = true)
        assertEquals(ClipTrimMath.Commit.Move(2 * sec), c)
    }

    @Test
    fun still_right_stretches_span() {
        val p = ClipTrimMath.preview(image(), dxPx = pxOf(1 * sec), pxPerUs = pxPerUs, left = false)
        assertEquals(1 * sec, p.startUs)
        assertEquals(5 * sec, p.stillDurationUs)

        val c = ClipTrimMath.commit(image(), dxPx = pxOf(1 * sec), pxPerUs = pxPerUs, left = false)
        assertEquals(ClipTrimMath.Commit.Trim(0L, 5 * sec), c)
    }

    // --- clamps (冒: a handle stops at the material edge) -----------------------

    @Test
    fun media_clamps_bound_handles_to_source_headroom() {
        val clip = media(outUs = 8 * sec) // 2 s of source headroom on the right
        val cl = ClipTrimMath.clamps(clip, pxPerUs)
        assertEquals(pxOf(2 * sec), cl.rightExtendPx, 0.01f)
        assertEquals(0f, cl.leftExtendPx, 0.01f) // in=0 and start=0
        assertEquals(pxOf(8 * sec - ClipTrimMath.MIN_CLIP_US), cl.maxShrinkPx, 0.01f)
    }

    @Test
    fun still_clamps_stretch_freely_on_both_ends() {
        val cl = ClipTrimMath.clamps(image(), pxPerUs)
        assertEquals(Float.MAX_VALUE, cl.rightExtendPx, 0.0f)
        // left bounded only by the timeline origin (start = 1 s)
        assertEquals(pxOf(1 * sec), cl.leftExtendPx, 0.01f)
    }
}
