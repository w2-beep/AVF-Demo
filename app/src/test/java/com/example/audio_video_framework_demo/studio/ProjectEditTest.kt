package com.example.audio_video_framework_demo.studio

import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.EditProject
import com.example.audio_video_framework_demo.studio.model.EditTrack
import com.example.audio_video_framework_demo.studio.model.ProjectEdit
import com.example.audio_video_framework_demo.studio.model.TrackKind
import com.example.audio_video_framework_demo.studio.model.apply
import org.junit.Assert.assertEquals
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
}
