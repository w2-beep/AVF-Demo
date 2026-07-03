package com.example.audio_video_framework_demo.studio

import com.example.audio_video_framework_demo.studio.model.ClipTransition
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.TransitionMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-testable boundary-Transition legality (feature-workflow §2). Locks the clamp
 * that mirrors native's validate_timeline_transitions so a reconcile can never fail
 * prepare(): D ≤ 2·min(A,B), shared-clip half-window budget, and orphan dropping.
 */
class TransitionMathTest {

    private val sec = 1_000_000L

    /** Gapless clips laid out in order, each [durUs] long. */
    private fun clips(vararg durUs: Long): List<EditClip> {
        var start = 0L
        return durUs.mapIndexed { i, d ->
            val c = EditClip(
                id = "c$i", sourceUri = "file://c$i.mp4",
                sourceInUs = 0L, sourceOutUs = d, sourceDurationUs = d,
                timelineStartUs = start,
            )
            start += d
            c
        }
    }

    @Test
    fun clamps_to_twice_shorter_clip() {
        val cs = clips(1 * sec, 3 * sec)
        val out = TransitionMath.reconcile(cs, listOf(ClipTransition("c0", "dissolve", 10 * sec)))
        assertEquals(1, out.size)
        assertEquals(2 * sec, out[0].durationUs) // 2 * min(1s, 3s)
    }

    @Test
    fun keeps_a_window_that_already_fits() {
        val cs = clips(4 * sec, 4 * sec)
        val out = TransitionMath.reconcile(cs, listOf(ClipTransition("c0", "fade", 1 * sec)))
        assertEquals(1 * sec, out[0].durationUs)
    }

    @Test
    fun drops_a_transition_with_no_outgoing_clip() {
        val cs = clips(2 * sec, 2 * sec)
        val out = TransitionMath.reconcile(cs, listOf(ClipTransition("missing", "dissolve", 1 * sec)))
        assertTrue(out.isEmpty())
    }

    @Test
    fun drops_a_transition_on_the_last_boundary() {
        val cs = clips(2 * sec, 2 * sec)
        // "c1" is the last clip → no incoming clip after it.
        val out = TransitionMath.reconcile(cs, listOf(ClipTransition("c1", "dissolve", 1 * sec)))
        assertTrue(out.isEmpty())
    }

    /** Two windows share the middle clip; greedy left→right keeps the first at its
     *  clamp and drops the second once the shared clip's budget is spent. */
    @Test
    fun adjacent_windows_cannot_overrun_a_shared_clip() {
        val cs = clips(2 * sec, 2 * sec, 2 * sec)
        val out = TransitionMath.reconcile(cs, listOf(
            ClipTransition("c0", "dissolve", 4 * sec),
            ClipTransition("c1", "wipe-left", 4 * sec),
        ))
        assertEquals(1, out.size)
        assertEquals("c0", out[0].afterClipId)
        assertEquals(4 * sec, out[0].durationUs) // 2*min(2,2)=4s; eats all of c1's head
    }

    @Test
    fun both_windows_survive_when_the_shared_clip_is_long_enough() {
        val cs = clips(2 * sec, 4 * sec, 2 * sec)
        val out = TransitionMath.reconcile(cs, listOf(
            ClipTransition("c0", "dissolve", 2 * sec),
            ClipTransition("c1", "fade", 2 * sec),
        )).sortedBy { it.afterClipId }
        assertEquals(2, out.size)
        assertEquals(2 * sec, out[0].durationUs)
        assertEquals(2 * sec, out[1].durationUs)
    }

    @Test
    fun collapses_to_a_cut_when_window_falls_below_minimum() {
        // A 40ms clip can lend at most 40ms per side → D = 80ms < MIN_US → dropped.
        val cs = clips(40_000L, 2 * sec)
        val out = TransitionMath.reconcile(cs, listOf(ClipTransition("c0", "dissolve", 5 * sec)))
        assertTrue(out.isEmpty())
    }
}
