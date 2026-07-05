package com.example.audio_video_framework_demo.studio

import com.example.audio_video_framework_demo.studio.model.EditProject
import com.example.audio_video_framework_demo.studio.model.EffectCatalog
import com.example.audio_video_framework_demo.studio.model.EffectSegment
import com.example.audio_video_framework_demo.studio.model.ProjectEdit
import com.example.audio_video_framework_demo.studio.model.apply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-testable Effect Segment math (特效段, avf ADR-0046 / demo ADR-0009). Pure
 * [EditProject.apply] transforms + the [EffectCatalog] 强度→param mapping — no
 * Android, no engine.
 */
class EffectSegmentTest {

    private fun seg(id: String, name: String = "vignette", start: Long = 0L,
                    dur: Long = ProjectEdit.EFFECT_DEFAULT_US, intensity: Float = 0.6f) =
        EffectSegment(id, name, start, dur, intensity)

    private fun projectWith(vararg segs: EffectSegment): EditProject {
        var p = EditProject()
        segs.forEach { p = p.apply(ProjectEdit.AddEffect(it)) }
        return p
    }

    @Test
    fun add_appends_in_declaration_order() {
        val p = projectWith(seg("s0", "vignette"), seg("s1", "blur"))
        assertEquals(listOf("s0", "s1"), p.effectSegments.map { it.id })
        assertEquals("blur", p.effectSegments.last().effectName)
    }

    @Test
    fun add_overlapping_auto_stacks_onto_next_lane() {
        // Both dropped at t=0 (overlap in time) → s1 lands on lane 1, not lane 0.
        val p = projectWith(seg("s0", start = 0L), seg("s1", "blur", start = 0L))
        assertEquals(0, p.findEffectSegment("s0")!!.laneIndex)
        assertEquals(1, p.findEffectSegment("s1")!!.laneIndex)
        assertEquals(2, p.effectLaneCount)
    }

    @Test
    fun add_non_overlapping_reuses_lane_0() {
        // s0 [0,3s), s1 [3s,6s) don't overlap → both fit on lane 0.
        val p = projectWith(seg("s0", start = 0L, dur = 3_000_000L),
                            seg("s1", "blur", start = 3_000_000L, dur = 3_000_000L))
        assertEquals(0, p.findEffectSegment("s0")!!.laneIndex)
        assertEquals(0, p.findEffectSegment("s1")!!.laneIndex)
        assertEquals(1, p.effectLaneCount)
    }

    @Test
    fun move_to_new_lane_then_repack_drops_emptied_source_lane() {
        // s0 alone on lane 0. Drag it to a "new" lane index 1 → repack pulls it
        // back to lane 0 (the source lane emptied), start still applied.
        var p = projectWith(seg("s0", start = 0L))
        p = p.apply(ProjectEdit.MoveEffect("s0", 1_000_000L, 1))
        val s = p.findEffectSegment("s0")!!
        assertEquals(1_000_000L, s.startUs)
        assertEquals(0, s.laneIndex)
        assertEquals(1, p.effectLaneCount)
    }

    @Test
    fun move_lane_is_clamped_no_lane_explosion() {
        // Two overlapping segments → lanes {0,1}, count 2. Dragging s0 way past the
        // bottom (lane 9) clamps to one new lane then repacks: no 10-lane blow-up,
        // and s0 ends BELOW s1 (higher index) as dragged.
        var p = projectWith(seg("s0", start = 0L), seg("s1", "blur", start = 0L))
        p = p.apply(ProjectEdit.MoveEffect("s0", 0L, 9))
        assertEquals(2, p.effectLaneCount)
        assertEquals(0, p.findEffectSegment("s1")!!.laneIndex)
        assertEquals(1, p.findEffectSegment("s0")!!.laneIndex)
    }

    @Test
    fun delete_repacks_lanes_contiguously() {
        // s0 lane 0, s1 lane 1 (overlap). Delete s0 → s1 repacks to lane 0.
        var p = projectWith(seg("s0", start = 0L), seg("s1", "blur", start = 0L))
        p = p.apply(ProjectEdit.DeleteEffect("s0"))
        assertEquals(0, p.findEffectSegment("s1")!!.laneIndex)
        assertEquals(1, p.effectLaneCount)
    }

    @Test
    fun add_clamps_duration_to_minimum() {
        val p = projectWith(seg("s0", dur = 1_000L))
        assertEquals(ProjectEdit.EFFECT_MIN_US, p.effectSegments.first().durationUs)
    }

    @Test
    fun move_sets_start_clamped_non_negative() {
        var p = projectWith(seg("s0", start = 0L))
        p = p.apply(ProjectEdit.MoveEffect("s0", 2_000_000L, 0))
        assertEquals(2_000_000L, p.findEffectSegment("s0")!!.startUs)
        p = p.apply(ProjectEdit.MoveEffect("s0", -5_000L, 0))
        assertEquals(0L, p.findEffectSegment("s0")!!.startUs)
    }

    @Test
    fun trim_clamps_start_and_min_duration() {
        var p = projectWith(seg("s0"))
        p = p.apply(ProjectEdit.TrimEffect("s0", -1_000L, 100L))
        val s = p.findEffectSegment("s0")!!
        assertEquals(0L, s.startUs)
        assertEquals(ProjectEdit.EFFECT_MIN_US, s.durationUs)
    }

    @Test
    fun set_effect_swaps_name_and_intensity() {
        var p = projectWith(seg("s0", "vignette", intensity = 0.6f))
        p = p.apply(ProjectEdit.SetEffect("s0", "mosaic", 0.9f))
        val s = p.findEffectSegment("s0")!!
        assertEquals("mosaic", s.effectName)
        assertEquals(0.9f, s.intensity, 1e-6f)
    }

    @Test
    fun set_intensity_is_clamped() {
        var p = projectWith(seg("s0"))
        p = p.apply(ProjectEdit.SetEffectIntensity("s0", 5f))
        assertEquals(1f, p.findEffectSegment("s0")!!.intensity, 1e-6f)
    }

    @Test
    fun delete_removes_segment() {
        var p = projectWith(seg("s0"), seg("s1", "blur"))
        p = p.apply(ProjectEdit.DeleteEffect("s0"))
        assertEquals(listOf("s1"), p.effectSegments.map { it.id })
        assertNull(p.findEffectSegment("s0"))
    }

    @Test
    fun duplicate_places_copy_contiguously_after_original() {
        var p = projectWith(seg("s0", "vignette", start = 1_000_000L, dur = 2_000_000L, intensity = 0.4f))
        p = p.apply(ProjectEdit.DuplicateEffect("s0", "s1"))
        assertEquals(2, p.effectSegments.size)
        val dup = p.findEffectSegment("s1")!!
        assertEquals(3_000_000L, dup.startUs)   // original endUs
        assertEquals(2_000_000L, dup.durationUs)
        assertEquals("vignette", dup.effectName)
        assertEquals(0.4f, dup.intensity, 1e-6f)
    }

    @Test
    fun split_cuts_into_two_at_playhead_preserving_order() {
        var p = projectWith(seg("s0", "blur", start = 0L, dur = 4_000_000L),
                            seg("s1", "vignette", start = 0L, dur = 4_000_000L))
        p = p.apply(ProjectEdit.SplitEffect("s0", "s0b", atUs = 1_000_000L))
        // s0 → [0,1s), s0b → [1s,4s), inserted right after s0; s1 untouched at end.
        assertEquals(listOf("s0", "s0b", "s1"), p.effectSegments.map { it.id })
        assertEquals(1_000_000L, p.findEffectSegment("s0")!!.durationUs)
        val right = p.findEffectSegment("s0b")!!
        assertEquals(1_000_000L, right.startUs)
        assertEquals(3_000_000L, right.durationUs)
        assertEquals("blur", right.effectName)
    }

    @Test
    fun split_is_noop_when_cut_outside_or_below_min() {
        val base = projectWith(seg("s0", start = 0L, dur = 4_000_000L))
        // At the very start / end → outside the open interval.
        assertEquals(base, base.apply(ProjectEdit.SplitEffect("s0", "x", atUs = 0L)))
        assertEquals(base, base.apply(ProjectEdit.SplitEffect("s0", "x", atUs = 4_000_000L)))
        // A half below EFFECT_MIN_US (0.5s) → rejected.
        assertEquals(base, base.apply(ProjectEdit.SplitEffect("s0", "x", atUs = 100_000L)))
    }

    @Test
    fun overlapping_segments_both_kept() {
        // 剪映 特效 stack: two overlapping segments coexist (engine chains them).
        val p = projectWith(seg("s0", start = 0L, dur = 3_000_000L),
                            seg("s1", "blur", start = 1_000_000L, dur = 3_000_000L))
        assertEquals(2, p.effectSegments.size)
    }

    @Test
    fun catalogue_maps_intensity_to_primary_param() {
        // grayscale u_intensity 0..1: intensity 0.5 → 0.5.
        val (key, value) = EffectCatalog.paramFor("grayscale", 0.5f)!!
        assertEquals("u_intensity", key)
        assertEquals(0.5f, value, 1e-6f)
    }

    @Test
    fun catalogue_mosaic_intensity_is_reversed() {
        // 马赛克: more 强度 = fewer, blockier cells (lo=120 > hi=12).
        val subtle = EffectCatalog.paramFor("mosaic", 0f)!!.second
        val blocky = EffectCatalog.paramFor("mosaic", 1f)!!.second
        assertTrue(subtle > blocky)
    }

    @Test
    fun catalogue_invert_has_no_adjustable_param() {
        assertNull(EffectCatalog.paramFor("invert", 0.5f))
    }

    @Test
    fun catalogue_labels_are_chinese() {
        assertEquals("暗角", EffectCatalog.label("vignette"))
        assertEquals("频闪", EffectCatalog.label("strobe"))
    }

    @Test
    fun catalogue_names_match_native_effect_shape() {
        // Every catalogue entry has a non-empty name + label.
        assertTrue(EffectCatalog.all.isNotEmpty())
        EffectCatalog.all.forEach {
            assertTrue(it.name.isNotEmpty())
            assertTrue(it.label.isNotEmpty())
        }
        assertNotNull(EffectCatalog.def("pulse"))
    }
}
