package com.example.audio_video_framework_demo.studio.model

import com.example.audio_video_framework_demo.studio.model.EditProject.Companion.MAIN_VIDEO_TRACK
import com.example.audio_video_framework_demo.studio.model.EditProject.Companion.OVERLAY_TRACK_PREFIX
import com.example.audio_video_framework_demo.studio.model.EditProject.Companion.TEXT_TRACK_PREFIX
import kotlin.math.roundToLong

/**
 * The pure editing vocabulary (MVI, ADR-0001). Each [ProjectEdit] maps to one
 * pure transform [EditProject.apply] returning a new immutable [EditProject].
 * All ids are supplied by the caller so the reducer stays deterministic and
 * host-testable. The Video track is kept gapless (剪映 main-track behaviour);
 * Text tracks allow free placement (overlays), stacking onto a new track when
 * two text clips would overlap.
 */
sealed interface ProjectEdit {
    /** Append already-formed clips to the end of the main Video track. */
    data class Import(val clips: List<EditClip>) : ProjectEdit

    /** Split the clip at an absolute timeline position; [newClipId] names the
     *  right half. */
    data class Split(val clipId: String, val atTimelineUs: Long, val newClipId: String) : ProjectEdit

    data class Delete(val clipId: String) : ProjectEdit

    /** Reorder a clip to an absolute timeline position (Video track re-packs
     *  gaplessly; Text track positions freely). */
    data class Move(val clipId: String, val toTimelineUs: Long) : ProjectEdit

    /** Move an overlay (still) clip to ANOTHER track at an absolute timeline
     *  position (剪映 长按换轨, ADR-0005). [targetTrackId] is a concrete track id:
     *  an existing text lane, or a brand-new lane id minted by the gesture layer
     *  (created on demand here). No-op if the drop would overlap an existing clip
     *  on the target lane (a single lane renders one clip at a time). The source
     *  lane is dropped if it becomes empty and is not the main video track. */
    data class MoveToTrack(
        val clipId: String,
        val targetTrackId: String,
        val toTimelineUs: Long,
    ) : ProjectEdit

    /** Re-trim a clip. For a still clip the args are treated as the desired
     *  duration range (out-in). */
    data class Trim(val clipId: String, val newSourceInUs: Long, val newSourceOutUs: Long) : ProjectEdit

    data class SetSpeed(val clipId: String, val speed: Float, val pitchFollow: Boolean) : ProjectEdit

    /** Reverse (倒放, CONTEXT "Reverse" / avf ADR-0031): flip a media clip's
     *  [EditClip.reversed] so it plays its trimmed source span backwards. A pure
     *  re-parameterisation — whole-source reverse mirrors the trim at prepare()
     *  but keeps the same trim span + Speed, so the timeline duration and gapless
     *  packing are unchanged (no repack). No-op on a still (Text / Image / Freeze):
     *  a still has no reversible source span. Realising it needs the reversed
     *  rendition materialized first ([NativeEditor.materializeReversals]); the
     *  ViewModel drives that async before reconciling the preview. */
    data class SetReversed(val clipId: String, val reversed: Boolean) : ProjectEdit

    /** Add a pre-formed Text Clip; placed on a text track at its timelineStart. */
    data class AddText(val clip: EditClip) : ProjectEdit

    /** Add a pre-formed overlay media (画中画, ADR-0006) clip — a video or image
     *  Clip placed on an [TrackKind.Overlay] lane at its timelineStart. Mirrors
     *  [AddText]: reuses a non-overlapping overlay lane or mints a new one when
     *  the clip would overlap; capped at [EditProject.MAX_OVERLAY_LANES]. */
    data class AddOverlay(val clip: EditClip) : ProjectEdit

    /** Set a Text Clip's content (剪映 live 逐字编辑). A pure re-parameterisation:
     *  the still duration is unchanged, so it never alters timing → no repack. */
    data class SetText(val clipId: String, val content: String) : ProjectEdit

    /** Set a Text Clip's per-glyph entrance animation (剪映 文字→动画, CONTEXT
     *  "TextAnim"). A pure re-parameterisation — the curves never change clip
     *  timing → no repack; committed via a warm Reconcile that stages the anim
     *  into the core's text_anim (issue 0038). [textAnim] == TextAnim() clears it
     *  back to 无 (static cache fast path). */
    data class SetTextAnim(
        val clipId: String,
        val textAnim: com.example.audio_video_framework_demo.TextAnim,
    ) : ProjectEdit

    /** Set a Text Clip's whole look (剪映 文字→样式/花字, ADR-0036): fill colour,
     *  outline, shadow, background, glow, gradient, alignment, spacing — carried
     *  as one [com.example.audio_video_framework_demo.TextStyle]. A pure
     *  re-parameterisation: styling never changes clip timing → no repack;
     *  committed via a warm Reconcile that re-adds the text clip (stable id) with
     *  the new style, the same path as [SetText]/[SetTextAnim]. */
    data class SetTextStyle(
        val clipId: String,
        val textStyle: com.example.audio_video_framework_demo.TextStyle,
    ) : ProjectEdit

    /** Set a clip's static Layout transform (canvas direct manipulation,
     *  ADR-0003). A pure re-parameterisation: it never moves the clip on the
     *  timeline, so no repack is needed. */
    data class SetTransform(
        val clipId: String,
        val scale: Float,
        val translateX: Float,
        val translateY: Float,
        val rotationDeg: Float,
    ) : ProjectEdit

    /** Replace a clip's whole 剪映-style grouped Keyframe list (demo ADR-0004).
     *  A pure re-parameterisation (Keyframes never change clip timing → no
     *  repack); committed via a warm Reconcile that expands them into the core's
     *  per-channel Property Curves. [staticXf] (when non-null) also pins the
     *  clip's static transform + opacity — used when CLEARING the last Keyframe
     *  so the picture holds its last animated pose instead of snapping to
     *  identity. */
    data class SetKeyframes(
        val clipId: String,
        val keyframes: List<ClipKeyframe>,
        val staticXf: XfSnapshot? = null,
    ) : ProjectEdit

    /** Set a clip's static opacity (used when the clip has no Keyframes). A pure
     *  re-parameterisation, no repack. */
    data class SetOpacity(val clipId: String, val opacity: Float) : ProjectEdit

    /** Freeze (定格, CONTEXT "Freeze" / ADR-0032): split the video clip at
     *  [atTimelineUs] and insert a still clip holding the frame at that point for
     *  [freezeDurationUs]. The clip becomes `left | freeze | right`; [freezeClipId]
     *  names the inserted still and [rightClipId] the trailing half. Only valid on
     *  a forward (non-reversed) media clip with the playhead strictly inside it. */
    data class Freeze(
        val clipId: String,
        val atTimelineUs: Long,
        val freezeClipId: String,
        val rightClipId: String,
        val freezeDurationUs: Long,
    ) : ProjectEdit

    /** Add (or replace) the boundary Transition after [afterClipId] on [trackId]
     *  (剪映 转场, avf ADR-0029/0030). [durationUs] is the window D straddling the
     *  boundary; [TransitionMath] clamps it legal and drops it if the boundary is
     *  invalid, so a reconcile never trips native validation. */
    data class AddTransition(
        val trackId: String,
        val afterClipId: String,
        val name: String,
        val durationUs: Long,
    ) : ProjectEdit

    /** Remove the boundary Transition after [afterClipId] on [trackId] (转场→无). */
    data class RemoveTransition(val trackId: String, val afterClipId: String) : ProjectEdit

    /** Set the Canvas Ratio (画布比例, CONTEXT.md) by writing the concrete Project
     *  Resolution. A pure re-parameterisation: it reshapes the canvas only — every
     *  clip keeps its normalized Layout / transform / Keyframes, so it never changes
     *  clip timing → no repack. The engine pushes it HOT via setProjectResolution. */
    data class SetCanvasSize(val width: Int, val height: Int) : ProjectEdit

    // --- Effect Segments (特效段, 剪映 画面特效, avf ADR-0046 / demo ADR-0009) ------

    /** Add an Effect Segment. 剪映 auto-stack: the reducer places it on the lowest
     *  Effect Lane that is free at its `[start,end)` time (a new lane if all are
     *  occupied, capped at [EditProject.MAX_EFFECT_LANES]) — so a new effect never
     *  hides one already at the playhead. The incoming [segment].laneIndex is
     *  ignored. Placed at [segment].startUs with its own duration. */
    data class AddEffect(val segment: EffectSegment) : ProjectEdit

    /** Move an Effect Segment to an absolute timeline start ([toStartUs], clamped
     *  ≥ 0) and Effect Lane ([toLane], 剪映 长按跨轨移动). [toLane] is clamped to
     *  `0..min(laneCount, MAX_EFFECT_LANES-1)` so a drag can mint at most one new
     *  lane; emptied lanes are re-packed away. Lane order = engine z-order. */
    data class MoveEffect(val id: String, val toStartUs: Long, val toLane: Int) : ProjectEdit

    /** Re-trim an Effect Segment (drag either edge). [newStartUs] clamped ≥ 0,
     *  duration clamped ≥ [EFFECT_MIN_US]. */
    data class TrimEffect(val id: String, val newStartUs: Long, val newDurationUs: Long) : ProjectEdit

    /** Swap an Effect Segment's effect (换特效); resets 强度 to the new effect's
     *  default so a nonsensical carried-over value never applies. */
    data class SetEffect(val id: String, val effectName: String, val intensity: Float) : ProjectEdit

    /** Commit an Effect Segment's 强度 (松手时折一个 undo; the live drag went
     *  through the engine's hot setter, not this reducer). */
    data class SetEffectIntensity(val id: String, val intensity: Float) : ProjectEdit

    /** Remove an Effect Segment (特效→删除). */
    data class DeleteEffect(val id: String) : ProjectEdit

    /** Duplicate an Effect Segment (特效→复制): same effect/强度/时长, placed
     *  contiguously right after the original ([newId] minted by the caller — the
     *  reducer stays pure). Overlaps are allowed, so it always lands. */
    data class DuplicateEffect(val id: String, val newId: String) : ProjectEdit

    /** Split an Effect Segment at [atUs] (特效→分割): the original keeps
     *  `[start, atUs)`, a new segment ([newId]) takes `[atUs, end)` with the same
     *  effect + 强度. No-op unless the cut is strictly inside AND both halves are
     *  ≥ [EFFECT_MIN_US] (mirrors the clip split's min-length guard). */
    data class SplitEffect(val id: String, val newId: String, val atUs: Long) : ProjectEdit

    companion object {
        /** Minimum Effect Segment length (剪映 lower bound), 0.5s. */
        const val EFFECT_MIN_US = 500_000L
        /** Default Effect Segment length when dropped at the playhead, 3s. */
        const val EFFECT_DEFAULT_US = 3_000_000L
    }
}

fun EditProject.apply(edit: ProjectEdit): EditProject {
    val next = when (edit) {
        is ProjectEdit.Import -> applyImport(edit)
        is ProjectEdit.Split -> applySplit(edit)
        is ProjectEdit.Delete -> applyDelete(edit)
        is ProjectEdit.Move -> applyMove(edit)
        is ProjectEdit.MoveToTrack -> applyMoveToTrack(edit)
        is ProjectEdit.Trim -> applyTrim(edit)
        is ProjectEdit.SetSpeed -> applySetSpeed(edit)
        is ProjectEdit.SetReversed -> applySetReversed(edit)
        is ProjectEdit.AddText -> applyAddText(edit)
        is ProjectEdit.AddOverlay -> applyAddOverlay(edit)
        is ProjectEdit.SetText -> applySetText(edit)
        is ProjectEdit.SetTextAnim -> applySetTextAnim(edit)
        is ProjectEdit.SetTextStyle -> applySetTextStyle(edit)
        is ProjectEdit.SetTransform -> applySetTransform(edit)
        is ProjectEdit.SetKeyframes -> applySetKeyframes(edit)
        is ProjectEdit.SetOpacity -> applySetOpacity(edit)
        is ProjectEdit.Freeze -> applyFreeze(edit)
        is ProjectEdit.AddTransition -> applyAddTransition(edit)
        is ProjectEdit.RemoveTransition -> applyRemoveTransition(edit)
        is ProjectEdit.SetCanvasSize -> applySetCanvasSize(edit)
        is ProjectEdit.AddEffect -> applyAddEffect(edit)
        is ProjectEdit.MoveEffect -> applyMoveEffect(edit)
        is ProjectEdit.TrimEffect -> applyTrimEffect(edit)
        is ProjectEdit.SetEffect -> applySetEffect(edit)
        is ProjectEdit.SetEffectIntensity -> applySetEffectIntensity(edit)
        is ProjectEdit.DeleteEffect -> applyDeleteEffect(edit)
        is ProjectEdit.DuplicateEffect -> applyDuplicateEffect(edit)
        is ProjectEdit.SplitEffect -> applySplitEffect(edit)
    }
    return if (next === this) this else next.normalizeToGrid()
}

// --- helpers ---------------------------------------------------------------

fun EditProject.normalizeToGrid(): EditProject {
    val fps = projectFps.coerceAtLeast(1)
    val minFxDur = TimelineGrid.quantizeDurationUs(ProjectEdit.EFFECT_MIN_US, fps)
    val normTracks = tracks.map { track ->
        val normClips = if (track.kind == TrackKind.Video) {
            packGapless(track.clips.map { c ->
                if (c.isStill) c.copy(stillDurationUs = TimelineGrid.quantizeDurationUs(c.stillDurationUs, fps))
                else c
            })
        } else {
            track.clips.map { it.snapToGrid(fps) }
        }
        val normTx = TransitionMath.reconcile(normClips, track.transitions)
        if (normClips == track.clips && normTx == track.transitions) track
        else track.copy(clips = normClips, transitions = normTx)
    }
    val normEffects = effectSegments.map { s ->
        val st = TimelineGrid.snapUs(s.startUs.coerceAtLeast(0L), fps)
        val dur = TimelineGrid.quantizeDurationUs(s.durationUs, fps).coerceAtLeast(minFxDur)
        if (st == s.startUs && dur == s.durationUs) s
        else s.copy(startUs = st, durationUs = dur)
    }
    if (normTracks == tracks && normEffects == effectSegments) return this
    return copy(tracks = normTracks, effectSegments = normEffects)
}

/**
 * Return a copy of this project with [transform] applied to clip [clipId]
 * (unchanged if absent), preserving timing (no repack). For silent, NON-undoable
 * derived updates — e.g. backfilling a Text Clip's measured source dimensions
 * (ADR-0003 demo Phase 2), which only feed the canvas selection box geometry and
 * must not push an edit onto the undo stack or trigger a rebuild.
 */
fun EditProject.mapClip(clipId: String, transform: (EditClip) -> EditClip): EditProject {
    val track = trackOf(clipId) ?: return this
    return replaceTrack(track.copy(clips = track.clips.map {
        if (it.id == clipId) transform(it) else it
    }))
}

/** Lay a Video track's clips gaplessly from 0 in timeline order (剪映 main track). */
private fun packGapless(clips: List<EditClip>): List<EditClip> {
    var cursor = 0L
    return clips.sortedBy { it.timelineStartUs }.map { c ->
        val placed = c.copy(timelineStartUs = cursor)
        cursor += placed.timelineDurationUs
        placed
    }
}

private fun EditClip.snapToGrid(fps: Int): EditClip {
    val snappedStart = TimelineGrid.snapUs(timelineStartUs.coerceAtLeast(0L), fps)
    return if (isStill) {
        copy(
            timelineStartUs = snappedStart,
            stillDurationUs = TimelineGrid.quantizeDurationUs(stillDurationUs, fps),
        )
    } else {
        copy(timelineStartUs = snappedStart)
    }
}

private fun EditProject.replaceTrack(track: EditTrack): EditProject =
    copy(tracks = tracks.map { if (it.id == track.id) track else it })

private fun EditProject.repackedVideo(track: EditTrack): EditTrack {
    val packed = if (track.kind == TrackKind.Video) track.copy(clips = packGapless(track.clips)) else track
    // Any structural / timing change to the clips can invalidate a boundary
    // Transition (orphaned by a delete, over-long after a trim, …); keep the set
    // legal so a reconcile never trips native's transition validation.
    return packed.copy(transitions = TransitionMath.reconcile(packed.clips, packed.transitions))
}

// --- edits -----------------------------------------------------------------

private fun EditProject.applyImport(edit: ProjectEdit.Import): EditProject {
    if (edit.clips.isEmpty()) return this
    val main = mainVideoTrack ?: EditTrack(MAIN_VIDEO_TRACK, TrackKind.Video)
    var cursor = main.endUs
    val appended = edit.clips.map { c ->
        val placed = c.copy(timelineStartUs = cursor)
        cursor += placed.timelineDurationUs
        placed
    }
    val merged = main.copy(clips = main.clips + appended)
    return if (mainVideoTrack == null) copy(tracks = listOf(merged) + tracks) else replaceTrack(merged)
}

private fun EditProject.applySplit(edit: ProjectEdit.Split): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val c = track.clips.first { it.id == edit.clipId }
    val at = TimelineGrid.snapUs(edit.atTimelineUs, projectFps)
    if (at <= c.timelineStartUs || at >= c.timelineEndUs) return this

    val (left, right) = if (c.isStill) {
        val leftDur = at - c.timelineStartUs
        val rightDur = c.timelineEndUs - at
        c.copy(stillDurationUs = leftDur) to
            c.copy(id = edit.newClipId, timelineStartUs = at, stillDurationUs = rightDur)
    } else {
        val s = if (c.speed > 0f) c.speed.toDouble() else 1.0
        val leftFrames = TimelineGrid.floorFrameIndex(at - c.timelineStartUs, projectFps)
        val exactDeltaTNs = leftFrames * TimelineGrid.frameDurationNs(projectFps)
        val srcAtT = (c.sourceInUs + ((exactDeltaTNs * s) / 1000.0).roundToLong())
            .coerceIn(c.sourceInUs + 1L, (c.effectiveSourceOutUs - 1L).coerceAtLeast(c.sourceInUs + 1L))
        c.copy(sourceOutUs = srcAtT) to
            c.copy(
                id = edit.newClipId,
                sourceInUs = srcAtT,
                sourceOutUs = c.effectiveSourceOutUs,
                timelineStartUs = at,
            )
    }
    val newClips = track.clips.flatMap { if (it.id == c.id) listOf(left, right) else listOf(it) }
    // The split clip keeps its id on the LEFT half, so a Transition on its former
    // right boundary would silently re-point to the new internal left|right cut.
    // Drop it (v1) rather than re-key; the user re-adds on the intended boundary.
    val prunedTx = track.transitions.filterNot { it.afterClipId == c.id }
    return replaceTrack(repackedVideo(track.copy(clips = newClips, transitions = prunedTx)))
}

private fun EditProject.applyFreeze(edit: ProjectEdit.Freeze): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val c = track.clips.first { it.id == edit.clipId }
    // Freeze only makes sense on a forward media clip (a still has no frame to
    // freeze; a reversed clip's source mapping is mirrored — out of scope here).
    if (c.isStill || c.reversed) return this
    val at = TimelineGrid.snapUs(edit.atTimelineUs, projectFps)
    if (at <= c.timelineStartUs || at >= c.timelineEndUs) return this

    val s = if (c.speed > 0f) c.speed.toDouble() else 1.0
    val leftFrames = TimelineGrid.floorFrameIndex(at - c.timelineStartUs, projectFps)
    val exactDeltaTNs = leftFrames * TimelineGrid.frameDurationNs(projectFps)
    val srcAtT = (c.sourceInUs + ((exactDeltaTNs * s) / 1000.0).roundToLong())
        .coerceIn(c.sourceInUs + 1L, (c.effectiveSourceOutUs - 1L).coerceAtLeast(c.sourceInUs + 1L))
    // left half plays up to the freeze point; the freeze holds srcAtT; the right
    // half resumes from srcAtT. Timeline positions are fixed up by repackGapless.
    val left = c.copy(sourceOutUs = srcAtT)
    val freeze = c.copy(
        id = edit.freezeClipId,
        sourceInUs = srcAtT,
        sourceOutUs = -1L,
        stillDurationUs = edit.freezeDurationUs.coerceAtLeast(1L),
        timelineStartUs = at,
        // A fresh freeze starts at identity transform; it carries the source
        // pixel dims so its canvas selection box hugs the frozen picture.
        speed = 1f,
        scale = 1f, translateX = 0f, translateY = 0f, rotationDeg = 0f,
    )
    val right = c.copy(
        id = edit.rightClipId,
        sourceInUs = srcAtT,
        sourceOutUs = c.effectiveSourceOutUs,
        timelineStartUs = at,
    )
    val newClips = track.clips.flatMap {
        if (it.id == c.id) listOf(left, freeze, right) else listOf(it)
    }
    // Same as Split: the frozen clip keeps its id on the left half, so drop any
    // Transition on its former right boundary rather than re-point it (v1).
    val prunedTx = track.transitions.filterNot { it.afterClipId == c.id }
    return replaceTrack(repackedVideo(track.copy(clips = newClips, transitions = prunedTx)))
}

private fun EditProject.applyDelete(edit: ProjectEdit.Delete): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val remaining = track.clips.filterNot { it.id == edit.clipId }
    val updated = repackedVideo(track.copy(clips = remaining))
    // Drop now-empty overlay lanes (text / 画中画) so the lane disappears; keep
    // the main video track.
    val cleaned = tracks.map { if (it.id == updated.id) updated else it }
        .filterNot { it.kind.isOverlayLane && it.clips.isEmpty() }
    return copy(tracks = cleaned)
}

private fun EditProject.applyMove(edit: ProjectEdit.Move): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val moved = track.clips.first { it.id == edit.clipId }.copy(timelineStartUs = edit.toTimelineUs.coerceAtLeast(0L))
    val others = track.clips.filterNot { it.id == edit.clipId }
    val updated = track.copy(clips = others + moved)
    return replaceTrack(repackedVideo(updated))
}

private fun EditProject.applyMoveToTrack(edit: ProjectEdit.MoveToTrack): EditProject {
    val src = trackOf(edit.clipId) ?: return this
    // Same-track drop folds into a plain Move (free positioning on a text lane).
    if (src.id == edit.targetTrackId) return applyMove(ProjectEdit.Move(edit.clipId, edit.toTimelineUs))
    val clip = src.clips.first { it.id == edit.clipId }
        .copy(timelineStartUs = edit.toTimelineUs.coerceAtLeast(0L))
        .snapToGrid(projectFps)
    val s = clip.timelineStartUs
    val e = clip.timelineEndUs
    val target = tracks.firstOrNull { it.id == edit.targetTrackId }
    // Reject (no-op) a drop that would overlap an existing clip on the target
    // lane — a single lane renders one clip at a time (ADR-0005).
    if (target != null && target.clips.any { it.timelineStartUs < e && s < it.timelineEndUs }) {
        return this
    }
    val srcRemaining = src.copy(clips = src.clips.filterNot { it.id == edit.clipId })
    val tracksWithoutClip = tracks.map { if (it.id == src.id) srcRemaining else it }
    val placed = if (target != null) {
        // Add to the existing target lane.
        tracksWithoutClip.map {
            if (it.id == target.id) it.copy(clips = it.clips + clip) else it
        }
    } else {
        // Mint the new lane (kind inferred from the clip; appended = top z, the
        // same convention as applyAddText/applyAddOverlay). A text clip mints a
        // Text lane; any media clip (video/image PiP) mints an Overlay lane —
        // never a Video lane, which would get gaplessly repacked (ADR-0006).
        val kind = if (clip.isText) TrackKind.Text else TrackKind.Overlay
        tracksWithoutClip + EditTrack(edit.targetTrackId, kind, listOf(clip))
    }
    // Drop the source lane if it emptied and is not the main video track.
    return copy(tracks = placed.filterNot {
        it.kind.isOverlayLane && it.clips.isEmpty()
    })
}

private fun EditProject.applyTrim(edit: ProjectEdit.Trim): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val c = track.clips.first { it.id == edit.clipId }
    val updatedClip = if (c.isStill) {
        val dur = (edit.newSourceOutUs - edit.newSourceInUs).coerceAtLeast(1L)
        c.copy(stillDurationUs = dur)
    } else {
        val maxOut = if (c.sourceDurationUs > 0) c.sourceDurationUs else Long.MAX_VALUE
        val inUs = edit.newSourceInUs.coerceIn(0L, maxOut - 1)
        val outUs = edit.newSourceOutUs.coerceIn(inUs + 1, maxOut)
        c.copy(sourceInUs = inUs, sourceOutUs = outUs)
    }
    val newClips = track.clips.map { if (it.id == c.id) updatedClip else it }
    return replaceTrack(repackedVideo(track.copy(clips = newClips)))
}

private fun EditProject.applySetSpeed(edit: ProjectEdit.SetSpeed): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val speed = edit.speed.coerceIn(0.1f, 10f)
    val newClips = track.clips.map {
        if (it.id == edit.clipId) it.copy(speed = speed, pitchFollow = edit.pitchFollow) else it
    }
    return replaceTrack(repackedVideo(track.copy(clips = newClips)))
}

private fun EditProject.applySetReversed(edit: ProjectEdit.SetReversed): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val c = track.clips.first { it.id == edit.clipId }
    // A still (Text / Image / Freeze) has no reversible source span (avf ADR-0031
    // ignores reversed for a Freeze; Text / Image carry no media source at all).
    if (c.isStill) return this
    if (c.reversed == edit.reversed) return this
    val newClips = track.clips.map {
        if (it.id == edit.clipId) it.copy(reversed = edit.reversed) else it
    }
    // Whole-source reverse keeps the trim span + Speed, so clip timing is unchanged
    // → no repack (mirrors applySetTransform / applySetSpeed's non-timing edits).
    return replaceTrack(track.copy(clips = newClips))
}

private fun EditProject.applySetText(edit: ProjectEdit.SetText): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val newClips = track.clips.map {
        if (it.id == edit.clipId) it.copy(text = edit.content) else it
    }
    // Content change never alters timing (still duration is fixed) → no repack.
    return replaceTrack(track.copy(clips = newClips))
}

private fun EditProject.applySetTextAnim(edit: ProjectEdit.SetTextAnim): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val newClips = track.clips.map {
        if (it.id == edit.clipId) it.copy(textAnim = edit.textAnim) else it
    }
    // Per-glyph animation never alters clip timing → no repack.
    return replaceTrack(track.copy(clips = newClips))
}

private fun EditProject.applySetTextStyle(edit: ProjectEdit.SetTextStyle): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val newClips = track.clips.map {
        if (it.id == edit.clipId) it.copy(textStyle = edit.textStyle) else it
    }
    // Styling never alters clip timing → no repack.
    return replaceTrack(track.copy(clips = newClips))
}

private fun EditProject.applySetTransform(edit: ProjectEdit.SetTransform): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val newClips = track.clips.map {
        if (it.id == edit.clipId) {
            it.copy(
                scale = edit.scale,
                translateX = edit.translateX,
                translateY = edit.translateY,
                rotationDeg = edit.rotationDeg,
            )
        } else {
            it
        }
    }
    // Pure re-parameterisation: do NOT repack (transform never changes timing).
    return replaceTrack(track.copy(clips = newClips))
}

private fun EditProject.applySetKeyframes(edit: ProjectEdit.SetKeyframes): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val newClips = track.clips.map {
        if (it.id == edit.clipId) {
            val withKeys = it.copy(keyframes = edit.keyframes.sortedBy { k -> k.atUs })
            edit.staticXf?.let { xf ->
                withKeys.copy(
                    scale = xf.scale,
                    translateX = xf.translateX,
                    translateY = xf.translateY,
                    rotationDeg = xf.rotationDeg,
                    opacity = xf.opacity,
                )
            } ?: withKeys
        } else {
            it
        }
    }
    // Keyframes never change clip timing → no repack.
    return replaceTrack(track.copy(clips = newClips))
}

private fun EditProject.applySetOpacity(edit: ProjectEdit.SetOpacity): EditProject {
    val track = trackOf(edit.clipId) ?: return this
    val op = edit.opacity.coerceIn(0f, 1f)
    val newClips = track.clips.map {
        if (it.id == edit.clipId) it.copy(opacity = op) else it
    }
    return replaceTrack(track.copy(clips = newClips))
}

private fun EditProject.applyAddText(edit: ProjectEdit.AddText): EditProject {
    val clip = edit.clip.snapToGrid(projectFps)
    val s = clip.timelineStartUs
    val e = clip.timelineEndUs
    val textTracks = tracks.filter { it.kind == TrackKind.Text }
    // Find a text track where the new clip does not overlap any existing clip.
    val host = textTracks.firstOrNull { t ->
        t.clips.none { it.timelineStartUs < e && s < it.timelineEndUs }
    }
    return if (host != null) {
        replaceTrack(host.copy(clips = host.clips + clip))
    } else {
        val newId = TEXT_TRACK_PREFIX + textTracks.size
        copy(tracks = tracks + EditTrack(newId, TrackKind.Text, listOf(clip)))
    }
}

private fun EditProject.applyAddOverlay(edit: ProjectEdit.AddOverlay): EditProject {
    val clip = edit.clip.snapToGrid(projectFps)
    val s = clip.timelineStartUs
    val e = clip.timelineEndUs
    val overlayTracks = tracks.filter { it.kind == TrackKind.Overlay }
    // Reuse an Overlay lane where the new clip does not overlap any existing clip.
    val host = overlayTracks.firstOrNull { t ->
        t.clips.none { it.timelineStartUs < e && s < it.timelineEndUs }
    }
    return when {
        host != null -> replaceTrack(host.copy(clips = host.clips + clip))
        // Cap reached: stack on the least-bad lane anyway would overlap; instead
        // place it on the last lane (free placement still allowed) — but never
        // mint beyond the cap. Falls back to appending onto the newest lane.
        overlayTracks.size >= EditProject.MAX_OVERLAY_LANES -> {
            val last = overlayTracks.last()
            replaceTrack(last.copy(clips = last.clips + clip))
        }
        else -> {
            val newId = OVERLAY_TRACK_PREFIX + overlayTracks.size
            copy(tracks = tracks + EditTrack(newId, TrackKind.Overlay, listOf(clip)))
        }
    }
}

private fun EditProject.applyAddTransition(edit: ProjectEdit.AddTransition): EditProject {
    val track = tracks.firstOrNull { it.id == edit.trackId } ?: return this
    // One Transition per boundary: replace any existing on this boundary.
    val others = track.transitions.filterNot { it.afterClipId == edit.afterClipId }
    val desired = others + ClipTransition(
        afterClipId = edit.afterClipId,
        name = edit.name,
        durationUs = edit.durationUs.coerceAtLeast(TransitionMath.MIN_US),
    )
    return replaceTrack(track.copy(transitions = TransitionMath.reconcile(track.clips, desired)))
}

private fun EditProject.applyRemoveTransition(edit: ProjectEdit.RemoveTransition): EditProject {
    val track = tracks.firstOrNull { it.id == edit.trackId } ?: return this
    val remaining = track.transitions.filterNot { it.afterClipId == edit.afterClipId }
    if (remaining.size == track.transitions.size) return this
    return replaceTrack(track.copy(transitions = remaining))
}

private fun EditProject.applySetCanvasSize(edit: ProjectEdit.SetCanvasSize): EditProject {
    // Reshape the canvas only; clips are untouched (normalized Layout re-fits at
    // composite time). No-op on a degenerate or unchanged size.
    if (edit.width <= 0 || edit.height <= 0) return this
    if (edit.width == projectWidth && edit.height == projectHeight) return this
    return copy(projectWidth = edit.width, projectHeight = edit.height)
}

// --- Effect Segments (特效段, avf ADR-0046 / demo ADR-0009) ---------------------

private fun EditProject.applyAddEffect(edit: ProjectEdit.AddEffect): EditProject {
    val minDur = TimelineGrid.quantizeDurationUs(ProjectEdit.EFFECT_MIN_US, projectFps)
    val start = TimelineGrid.snapUs(edit.segment.startUs.coerceAtLeast(0L), projectFps)
    val dur = TimelineGrid.quantizeDurationUs(edit.segment.durationUs, projectFps).coerceAtLeast(minDur)
    // 剪映 auto-stack: lowest lane free at this time (a new lane if all busy).
    val lane = lowestFreeEffectLane(start, start + dur)
    val seg = edit.segment.copy(
        startUs = start,
        durationUs = dur,
        intensity = edit.segment.intensity.coerceIn(0f, 1f),
        laneIndex = lane,
    )
    return copy(effectSegments = effectSegments + seg)
}

private fun EditProject.applyMoveEffect(edit: ProjectEdit.MoveEffect): EditProject {
    if (findEffectSegment(edit.id) == null) return this
    // Allow minting at most one new lane below the current stack (capped).
    val maxLane = minOf(effectLaneCount, EditProject.MAX_EFFECT_LANES - 1)
    val lane = edit.toLane.coerceIn(0, maxLane)
    val moved = copy(effectSegments = effectSegments.map {
        if (it.id == edit.id) it.copy(startUs = edit.toStartUs.coerceAtLeast(0L), laneIndex = lane) else it
    })
    return moved.repackEffectLanes()
}

/** Compact Effect Lane indices so occupied lanes are contiguous from 0, in their
 *  existing top-to-bottom order (剪映 removes an emptied 特效轨). Preserves z-order;
 *  only drops fully-empty lanes left by a delete / cross-lane move. */
private fun EditProject.repackEffectLanes(): EditProject {
    val occupied = effectSegments.map { it.laneIndex }.distinct().sorted()
    val remap = occupied.withIndex().associate { (newIdx, old) -> old to newIdx }
    if (occupied.withIndex().all { (i, old) -> i == old }) return this   // already tight
    return copy(effectSegments = effectSegments.map { it.copy(laneIndex = remap.getValue(it.laneIndex)) })
}

private fun EditProject.applyTrimEffect(edit: ProjectEdit.TrimEffect): EditProject {
    if (findEffectSegment(edit.id) == null) return this
    val start = edit.newStartUs.coerceAtLeast(0L)
    val dur = edit.newDurationUs.coerceAtLeast(ProjectEdit.EFFECT_MIN_US)
    return copy(effectSegments = effectSegments.map {
        if (it.id == edit.id) it.copy(startUs = start, durationUs = dur) else it
    })
}

private fun EditProject.applySetEffect(edit: ProjectEdit.SetEffect): EditProject {
    if (findEffectSegment(edit.id) == null) return this
    return copy(effectSegments = effectSegments.map {
        if (it.id == edit.id) {
            it.copy(effectName = edit.effectName, intensity = edit.intensity.coerceIn(0f, 1f))
        } else {
            it
        }
    })
}

private fun EditProject.applySetEffectIntensity(edit: ProjectEdit.SetEffectIntensity): EditProject {
    if (findEffectSegment(edit.id) == null) return this
    return copy(effectSegments = effectSegments.map {
        if (it.id == edit.id) it.copy(intensity = edit.intensity.coerceIn(0f, 1f)) else it
    })
}

private fun EditProject.applyDeleteEffect(edit: ProjectEdit.DeleteEffect): EditProject {
    val remaining = effectSegments.filterNot { it.id == edit.id }
    if (remaining.size == effectSegments.size) return this
    return copy(effectSegments = remaining).repackEffectLanes()
}

private fun EditProject.applyDuplicateEffect(edit: ProjectEdit.DuplicateEffect): EditProject {
    val src = findEffectSegment(edit.id) ?: return this
    // Contiguous copy right after the original, auto-laned so it never hides an
    // existing segment (starts at src.end → src's own lane is usually free).
    val start = src.endUs
    val lane = lowestFreeEffectLane(start, start + src.durationUs)
    val dup = src.copy(id = edit.newId, startUs = start, laneIndex = lane)
    return copy(effectSegments = effectSegments + dup)
}

private fun EditProject.applySplitEffect(edit: ProjectEdit.SplitEffect): EditProject {
    val src = findEffectSegment(edit.id) ?: return this
    val minDur = TimelineGrid.quantizeDurationUs(ProjectEdit.EFFECT_MIN_US, projectFps)
    val at = TimelineGrid.snapUs(edit.atUs, projectFps)
    // The cut must be strictly inside and leave both halves ≥ the min length.
    if (at <= src.startUs || at >= src.endUs) return this
    val leftDur = TimelineGrid.quantizeDurationUs(at - src.startUs, projectFps)
    val rightDur = TimelineGrid.quantizeDurationUs(src.endUs - at, projectFps)
    if (leftDur < minDur || rightDur < minDur) return this
    val left = src.copy(durationUs = leftDur)
    val right = src.copy(id = edit.newId, startUs = at, durationUs = rightDur)
    // Preserve list position (z-order): replace the original in place with its
    // left half, then insert the right half immediately after it.
    val out = buildList {
        for (s in effectSegments) {
            if (s.id == src.id) { add(left); add(right) } else add(s)
        }
    }
    return copy(effectSegments = out)
}
