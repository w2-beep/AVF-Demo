package com.example.audio_video_framework_demo.studio

import com.example.audio_video_framework_demo.TextAnim
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.EditProject
import com.example.audio_video_framework_demo.studio.model.EditTrack
import com.example.audio_video_framework_demo.studio.model.ProjectEdit
import com.example.audio_video_framework_demo.studio.model.TrackKind
import com.example.audio_video_framework_demo.studio.model.apply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-testable Timeline math (ADR-0001 / feature-workflow §2). Pure
 * [EditProject.apply] transforms, no Android.
 */
class ProjectEditTest {

    private fun videoClip(id: String, durUs: Long) = EditClip(
        id = id,
        sourceUri = "file://$id.mp4",
        sourceInUs = 0L,
        sourceOutUs = -1L,
        sourceDurationUs = durUs,
    )

    private fun projectWith(vararg clips: EditClip): EditProject {
        var p = EditProject(tracks = listOf(EditTrack(EditProject.MAIN_VIDEO_TRACK, TrackKind.Video)))
        p = p.apply(ProjectEdit.Import(clips.toList()))
        return p
    }

    @Test
    fun import_appends_gapless_on_main_track() {
        val p = projectWith(videoClip("a", 4_000_000), videoClip("b", 6_000_000))
        val clips = p.mainVideoTrack!!.sortedClips
        assertEquals(2, clips.size)
        assertEquals(0L, clips[0].timelineStartUs)
        assertEquals(4_000_000L, clips[1].timelineStartUs)
        assertEquals(10_000_000L, p.durationUs)
    }

    @Test
    fun image_clip_imports_as_a_still_and_extends_timeline_gaplessly() {
        val img = EditClip(
            id = "img",
            sourceUri = "",
            imageUri = "/storage/pic.png",
            stillDurationUs = 3_000_000,
            sourceWidth = 1920,
            sourceHeight = 1080,
        )
        val p = projectWith(videoClip("a", 4_000_000), img)
        val clips = p.mainVideoTrack!!.sortedClips
        assertEquals(2, clips.size)
        // Appended after the video, gapless; its stored duration is the timeline span.
        assertEquals(4_000_000L, clips[1].timelineStartUs)
        assertEquals(3_000_000L, clips[1].timelineDurationUs)
        assertEquals(7_000_000L, p.durationUs)
        // An Image Clip is a still, but NOT a Freeze (no media source) nor Text.
        assertTrue(clips[1].isImage)
        assertTrue(clips[1].isStill)
        assertTrue(!clips[1].isFreeze)
        assertTrue(!clips[1].isText)
    }

    @Test
    fun split_normal_clip_into_two_gapless_halves() {
        val p = projectWith(videoClip("a", 10_000_000))
        val out = p.apply(ProjectEdit.Split("a", 3_000_000, "a2"))
        val clips = out.mainVideoTrack!!.sortedClips
        assertEquals(2, clips.size)
        assertEquals(3_000_000L, clips[0].timelineDurationUs)
        assertEquals(7_000_000L, clips[1].timelineDurationUs)
        assertEquals(3_000_000L, clips[1].timelineStartUs)
        // total length unchanged by a split
        assertEquals(10_000_000L, out.durationUs)
    }

    @Test
    fun delete_ripples_later_clips_left() {
        val p = projectWith(videoClip("a", 4_000_000), videoClip("b", 4_000_000), videoClip("c", 4_000_000))
        val out = p.apply(ProjectEdit.Delete("b"))
        val clips = out.mainVideoTrack!!.sortedClips
        assertEquals(2, clips.size)
        assertEquals("a", clips[0].id)
        assertEquals("c", clips[1].id)
        assertEquals(4_000_000L, clips[1].timelineStartUs)
        assertEquals(8_000_000L, out.durationUs)
    }

    @Test
    fun move_reorders_and_repacks_gapless() {
        val p = projectWith(videoClip("a", 4_000_000), videoClip("b", 4_000_000))
        val out = p.apply(ProjectEdit.Move("a", 5_000_000))
        val clips = out.mainVideoTrack!!.sortedClips
        assertEquals("b", clips[0].id)
        assertEquals("a", clips[1].id)
        assertEquals(0L, clips[0].timelineStartUs)
        assertEquals(4_000_000L, clips[1].timelineStartUs)
    }

    @Test
    fun trim_changes_duration_and_ripples() {
        val p = projectWith(videoClip("a", 10_000_000), videoClip("b", 4_000_000))
        val out = p.apply(ProjectEdit.Trim("a", 2_000_000, 8_000_000))
        val clips = out.mainVideoTrack!!.sortedClips
        assertEquals(6_000_000L, clips[0].timelineDurationUs)
        assertEquals(6_000_000L, clips[1].timelineStartUs)
    }

    @Test
    fun set_speed_scales_timeline_duration() {
        val p = projectWith(videoClip("a", 4_000_000))
        val out = p.apply(ProjectEdit.SetSpeed("a", 2f, pitchFollow = false))
        assertEquals(2_000_000L, out.mainVideoTrack!!.sortedClips[0].timelineDurationUs)
    }

    @Test
    fun freeze_splits_into_left_freeze_right_and_extends_timeline() {
        val p = projectWith(videoClip("a", 10_000_000))
        val out = p.apply(
            ProjectEdit.Freeze(
                clipId = "a",
                atTimelineUs = 3_000_000,
                freezeClipId = "frz",
                rightClipId = "a2",
                freezeDurationUs = 2_000_000,
            ),
        )
        val clips = out.mainVideoTrack!!.sortedClips
        assertEquals(3, clips.size)
        // left | freeze | right, laid gaplessly.
        assertEquals("a", clips[0].id)
        assertEquals("frz", clips[1].id)
        assertEquals("a2", clips[2].id)
        assertEquals(3_000_000L, clips[0].timelineDurationUs)
        assertTrue(clips[1].isFreeze)
        assertEquals(2_000_000L, clips[1].timelineDurationUs)
        assertEquals(3_000_000L, clips[1].timelineStartUs)
        assertEquals(5_000_000L, clips[2].timelineStartUs)
        // The freeze adds its own duration on top of the original length.
        assertEquals(12_000_000L, out.durationUs)
        // The frozen frame is the source time at the playhead, shared by all three.
        assertEquals(3_000_000L, clips[1].sourceInUs)
    }

    @Test
    fun set_reversed_toggles_flag_without_changing_timing() {
        val p = projectWith(videoClip("a", 10_000_000), videoClip("b", 4_000_000))
        val out = p.apply(ProjectEdit.SetReversed("a", true))
        val a = out.mainVideoTrack!!.sortedClips[0]
        assertTrue(a.reversed)
        // Whole-source reverse mirrors the trim at prepare (avf ADR-0031) but keeps
        // the same trim span + Speed, so the timeline duration and gapless packing
        // are untouched — a pure re-parameterisation, no repack.
        assertEquals(p.durationUs, out.durationUs)
        assertEquals(
            p.mainVideoTrack!!.sortedClips[1].timelineStartUs,
            out.mainVideoTrack!!.sortedClips[1].timelineStartUs,
        )
        // Toggling back off restores a forward clip.
        val back = out.apply(ProjectEdit.SetReversed("a", false))
        assertFalse(back.mainVideoTrack!!.sortedClips[0].reversed)
    }

    @Test
    fun set_reversed_is_rejected_on_a_still_clip() {
        var p = projectWith(videoClip("a", 10_000_000))
        val t = EditClip(id = "t", sourceUri = "", text = "hi", stillDurationUs = 3_000_000, timelineStartUs = 0)
        p = p.apply(ProjectEdit.AddText(t))
        // A still (Text / Image / Freeze) has no reversible source span → no-op.
        assertEquals(p, p.apply(ProjectEdit.SetReversed("t", true)))
    }

    @Test
    fun freeze_is_rejected_on_a_still_clip() {
        var p = projectWith(videoClip("a", 10_000_000))
        val t = EditClip(id = "t", sourceUri = "", text = "hi", stillDurationUs = 3_000_000, timelineStartUs = 0)
        p = p.apply(ProjectEdit.AddText(t))
        val out = p.apply(
            ProjectEdit.Freeze("t", 1_000_000, "frz", "t2", 2_000_000),
        )
        // No-op: a Text/still clip has no frame to freeze.
        assertEquals(p, out)
    }

    @Test
    fun set_text_anim_sets_per_glyph_animation_without_changing_timing() {
        var p = projectWith(videoClip("a", 10_000_000))
        val t = EditClip(id = "t", sourceUri = "", text = "hi", stillDurationUs = 3_000_000, timelineStartUs = 0)
        p = p.apply(ProjectEdit.AddText(t))
        val before = p.findClip("t")!!
        assertTrue(before.textAnim.isEmpty())

        val anim = TextAnim.Presets.popIn()
        val out = p.apply(ProjectEdit.SetTextAnim("t", anim))
        val after = out.findClip("t")!!
        assertEquals(anim, after.textAnim)
        assertFalse(after.textAnim.isEmpty())
        // Pure re-parameterisation: timing/placement untouched (no repack).
        assertEquals(before.timelineStartUs, after.timelineStartUs)
        assertEquals(before.stillDurationUs, after.stillDurationUs)
        assertEquals(p.durationUs, out.durationUs)

        // 无 clears it back to the static-cache fast path.
        val cleared = out.apply(ProjectEdit.SetTextAnim("t", TextAnim())).findClip("t")!!
        assertTrue(cleared.textAnim.isEmpty())
    }

    @Test
    fun add_text_stacks_onto_new_track_when_overlapping() {
        var p = projectWith(videoClip("a", 10_000_000))
        val t1 = EditClip(id = "t1", sourceUri = "", text = "hello", stillDurationUs = 3_000_000, timelineStartUs = 0)
        val t2 = EditClip(id = "t2", sourceUri = "", text = "world", stillDurationUs = 3_000_000, timelineStartUs = 0)
        val t3 = EditClip(id = "t3", sourceUri = "", text = "again", stillDurationUs = 3_000_000, timelineStartUs = 5_000_000)
        p = p.apply(ProjectEdit.AddText(t1))
        p = p.apply(ProjectEdit.AddText(t2))
        p = p.apply(ProjectEdit.AddText(t3))
        val textTracks = p.tracks.filter { it.kind == TrackKind.Text }
        // t1 and t3 fit on one track; t2 overlaps t1 so it gets a second track.
        assertEquals(2, textTracks.size)
        assertTrue(textTracks.any { tt -> tt.clips.map { it.id }.toSet() == setOf("t1", "t3") })
        assertTrue(textTracks.any { tt -> tt.clips.map { it.id }.toSet() == setOf("t2") })
    }

    // --- transitions (剪映 转场, avf ADR-0029/0030) --------------------------

    private val main = EditProject.MAIN_VIDEO_TRACK

    @Test
    fun add_transition_attaches_to_the_boundary() {
        val p = projectWith(videoClip("a", 4_000_000), videoClip("b", 6_000_000))
            .apply(ProjectEdit.AddTransition(main, "a", "dissolve", 500_000))
        val tx = p.mainVideoTrack!!.transitions
        assertEquals(1, tx.size)
        assertEquals("a", tx[0].afterClipId)
        assertEquals("dissolve", tx[0].name)
        assertEquals(500_000L, tx[0].durationUs)
    }

    @Test
    fun add_transition_replaces_an_existing_one_on_the_same_boundary() {
        val p = projectWith(videoClip("a", 4_000_000), videoClip("b", 6_000_000))
            .apply(ProjectEdit.AddTransition(main, "a", "dissolve", 500_000))
            .apply(ProjectEdit.AddTransition(main, "a", "wipe-left", 800_000))
        val tx = p.mainVideoTrack!!.transitions
        assertEquals(1, tx.size)
        assertEquals("wipe-left", tx[0].name)
        assertEquals(800_000L, tx[0].durationUs)
    }

    @Test
    fun remove_transition_clears_the_boundary() {
        val p = projectWith(videoClip("a", 4_000_000), videoClip("b", 6_000_000))
            .apply(ProjectEdit.AddTransition(main, "a", "dissolve", 500_000))
            .apply(ProjectEdit.RemoveTransition(main, "a"))
        assertTrue(p.mainVideoTrack!!.transitions.isEmpty())
    }

    @Test
    fun deleting_the_outgoing_clip_drops_its_transition() {
        val p = projectWith(videoClip("a", 4_000_000), videoClip("b", 6_000_000))
            .apply(ProjectEdit.AddTransition(main, "a", "dissolve", 500_000))
            .apply(ProjectEdit.Delete("a"))
        assertTrue(p.mainVideoTrack!!.transitions.isEmpty())
    }

    @Test
    fun trimming_a_clip_reclamps_its_transition() {
        // Trim "a" down to 0.2s so 2*min(0.2s, 6s) = 0.4s clamps the 0.5s window.
        val p = projectWith(videoClip("a", 4_000_000), videoClip("b", 6_000_000))
            .apply(ProjectEdit.AddTransition(main, "a", "dissolve", 500_000))
            .apply(ProjectEdit.Trim("a", 0L, 200_000))
        val tx = p.mainVideoTrack!!.transitions
        assertEquals(1, tx.size)
        assertEquals(400_000L, tx[0].durationUs)
    }

    @Test
    fun splitting_the_outgoing_clip_drops_its_transition() {
        val p = projectWith(videoClip("a", 10_000_000), videoClip("b", 6_000_000))
            .apply(ProjectEdit.AddTransition(main, "a", "dissolve", 500_000))
            .apply(ProjectEdit.Split("a", 3_000_000, "a2"))
        assertTrue(p.mainVideoTrack!!.transitions.isEmpty())
    }

    @Test
    fun set_canvas_size_reshapes_without_touching_clips() {
        val p = projectWith(videoClip("a", 10_000_000))
        val out = p.apply(ProjectEdit.SetCanvasSize(1280, 720))
        assertEquals(1280, out.projectWidth)
        assertEquals(720, out.projectHeight)
        // Clips and timing are untouched by a ratio change (normalized Layout re-fits).
        assertEquals(p.mainVideoTrack!!.clips, out.mainVideoTrack!!.clips)
        assertEquals(p.durationUs, out.durationUs)
    }

    @Test
    fun set_canvas_size_ignores_degenerate_and_unchanged() {
        val p = projectWith(videoClip("a", 10_000_000))
        assertTrue(p === p.apply(ProjectEdit.SetCanvasSize(0, 720)))
        assertTrue(p === p.apply(ProjectEdit.SetCanvasSize(720, 1280))) // == default, unchanged
    }
}
