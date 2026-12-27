package com.example.audio_video_framework_demo.studio.model

import com.example.audio_video_framework_demo.EffectInstance
import com.example.audio_video_framework_demo.TextAnim
import com.example.audio_video_framework_demo.TextStyle
import kotlin.math.roundToLong

/**
 * The host-owned editable Timeline (ADR-0001, demo repo). An [EditProject] is an
 * immutable value that is the single source of truth for the Studio screen; the
 * native avf::Editor is rebuilt from it on each committed edit.
 *
 * Vocabulary follows avf/CONTEXT.md verbatim: Timeline / Track / Clip / Speed /
 * Reverse / Freeze / Layout / Text Clip. Times are microseconds (matching the
 * JNI add* overloads); transport converts to ms at the boundary.
 */

/** A layer in the Timeline. Audio is carried by Video clips. Three kinds:
 *  - [Video]   main media — the single gapless main track (track-0);
 *  - [Text]    stacked text overlays (剪映 文本轨道);
 *  - [Overlay] stacked video/image overlays (剪映 画中画, ADR-0006).
 *  [Text] and [Overlay] are both "overlay lanes": free-positioned, auto-stacked
 *  on time overlap, cross-lane draggable, lane-capped — see [TrackKind.isOverlayLane]. */
enum class TrackKind { Video, Text, Overlay }

/** Both Text and Overlay are overlay lanes (free placement, stacking, lane cap,
 *  cross-lane drag); only the main Video track is gapless. */
val TrackKind.isOverlayLane: Boolean get() = this == TrackKind.Text || this == TrackKind.Overlay

/**
 * A 剪映-style GROUPED Keyframe (demo ADR-0004): one anchor carrying a snapshot of
 * ALL keyframable channels at that time, so the timeline shows one diamond per
 * time. The engine expands each into the core's per-channel Property Curves at
 * add time (avf ADR-0033/0034).
 *
 * [atUs] is the clip's keyframe-anchor time — its meaning depends on the clip
 * kind (see [EditClip.keyframeAnchorAt]):
 *  - media clip → ABSOLUTE source-time µs (so it sticks to content under
 *    trim / Speed / Reverse, matching the core's source-time anchoring);
 *  - still clip (Text / Image / Freeze) → clip-relative TIMELINE-time µs from
 *    [EditClip.timelineStartUs] (the core evaluates a still's curves in
 *    clip-relative time).
 */
data class ClipKeyframe(
    val atUs: Long,
    val scale: Float = 1f,
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val rotationDeg: Float = 0f,
    val opacity: Float = 1f,
)

/** The resolved transform + opacity at a point in time (a Property Curve sample,
 *  or the clip's static fields when it has no Keyframes). */
data class XfSnapshot(
    val scale: Float,
    val translateX: Float,
    val translateY: Float,
    val rotationDeg: Float,
    val opacity: Float,
)

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/**
 * A positioned reference to a segment of a source (CONTEXT "Clip"): a source URI
 * + an in/out trim (source-time) + a position on a track (timeline-time) + a
 * Speed. Timeline duration is derived, except for a still clip (Freeze / Text
 * Clip) which stores [stillDurationUs].
 */
data class EditClip(
    val id: String,
    val sourceUri: String,
    val sourceInUs: Long = 0L,
    /** -1 = to end of source (resolved via [sourceDurationUs] when known). */
    val sourceOutUs: Long = -1L,
    val timelineStartUs: Long = 0L,
    val speed: Float = 1f,
    val pitchFollow: Boolean = false,
    val gain: Float = 1f,
    val opacity: Float = 1f,
    val reversed: Boolean = false,
    /** > 0 makes this a still clip: a Freeze (with [sourceUri]) or a Text Clip
     *  (with [text]); holds one picture for this timeline duration. */
    val stillDurationUs: Long = 0L,
    // Image Clip (CONTEXT "Image Clip"): the other still kind — its picture is a
    // decoded image FILE rather than a video frame (Freeze) or rasterized text.
    // Non-null path + [stillDurationUs] > 0 makes this an Image Clip; [sourceUri]
    // stays empty (no media source — the native Image Pass decodes [imageUri]).
    val imageUri: String? = null,
    // Text Clip (CONTEXT "Text Clip").
    val text: String? = null,
    /** The Text Clip's whole look — fill colour, outline, shadow, background,
     *  glow, gradient, alignment, spacing (ADR-0036). The fill colour lives HERE
     *  ([TextStyle.fillRgba]); a Text Clip always carries a non-null style. */
    val textStyle: TextStyle? = null,
    val textSizeFrac: Float = 0.08f,
    /** Per-glyph entrance animation (CONTEXT "TextAnim" / 文字动画, issue 0038):
     *  the 剪映 文字→动画 presets (打字机/弹入/上落). Empty TextAnim() = 无 (the
     *  Text Pass takes the ADR-0036 §8 static cache fast path). Staged into the
     *  clip's text_anim before addTextClip by [TimelineEngine]. NOT 特效/Effect —
     *  that is the separate Effect Definition concept (see [effects]). */
    val textAnim: TextAnim = TextAnim(),
    /** Per-clip Effect instances (CONTEXT "Effect"); placeholder UI in v1. */
    val effects: List<EffectInstance> = emptyList(),
    // Layout: normalized destination rectangle [0..1], top-left origin.
    val dstX: Float = 0f,
    val dstY: Float = 0f,
    val dstW: Float = 1f,
    val dstH: Float = 1f,
    // Layout transform (剪映 基础变换, ADR-0034 / ADR-0003 demo): a SIMILARITY
    // transform on top of the aspect-fitted dst rect, manipulated on the canvas.
    // [scale] multiplies about the fitted-box centre (1 = fit); [translateX] /
    // [translateY] shift in canvas-normalised fractions (right/down +);
    // [rotationDeg] rotates clockwise. Identity (default) = no transform.
    val scale: Float = 1f,
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val rotationDeg: Float = 0f,
    /** Best-effort known source length (us); -1 if unknown. Lets us resolve a
     *  -1 [sourceOutUs] and clamp trims. Backend may fill this later. */
    val sourceDurationUs: Long = -1L,
    /** Source pixel dimensions (probed on import); 0 if unknown. Lets the canvas
     *  draw a selection box that hugs the aspect-fitted picture (ADR-0003). */
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    /** 剪映-style GROUPED Keyframes (demo ADR-0004): each anchors a snapshot of the
     *  Layout transform + opacity. Empty = no animation (the static fields above
     *  are used verbatim — byte-identical to a clip with no Keyframes). Expanded
     *  into the core's per-channel Property Curves by the engine at add time. */
    val keyframes: List<ClipKeyframe> = emptyList(),
) {
    val hasKeyframes: Boolean get() = keyframes.isNotEmpty()
    val isText: Boolean get() = !text.isNullOrEmpty()
    val isImage: Boolean get() = !imageUri.isNullOrEmpty()
    val isFreeze: Boolean get() = !isText && !isImage && stillDurationUs > 0 && sourceUri.isNotEmpty()
    val isStill: Boolean get() = isText || isImage || isFreeze

    /** Effective source-out, resolving -1 to in + known duration (or a fallback). */
    val effectiveSourceOutUs: Long
        get() = when {
            sourceOutUs >= 0 -> sourceOutUs
            sourceDurationUs > 0 -> sourceInUs + sourceDurationUs
            else -> sourceInUs + DEFAULT_CLIP_US
        }

    /** Derived timeline duration (CONTEXT: derived, not stored — except stills). */
    val timelineDurationUs: Long
    get() {
        val rawUs = if (isStill) {
            stillDurationUs.coerceAtLeast(1L)
        } else {
            val s = if (speed > 0f) speed.toDouble() else 1.0
            ((effectiveSourceOutUs - sourceInUs) / s).roundToLong().coerceAtLeast(1L)
        }
        return TimelineGrid.quantizeDurationUs(rawUs)
    }

    val timelineEndUs: Long get() = timelineStartUs + timelineDurationUs

    // --- Keyframes (剪映 关键帧, demo ADR-0004) -----------------------------

    /** Map an absolute timeline playhead to this clip's keyframe-anchor axis:
     *  ABSOLUTE source-time for a media clip, clip-relative timeline-time for a
     *  still (see [ClipKeyframe.atUs]). Callers grid-snap [playheadUs] first. */
    fun keyframeAnchorAt(playheadUs: Long): Long = if (isStill) {
        (playheadUs - timelineStartUs).coerceAtLeast(0L)
    } else {
        val s = if (speed > 0f) speed.toDouble() else 1.0
        sourceInUs + ((playheadUs - timelineStartUs) * s).toLong()
    }

    /** Inverse of [keyframeAnchorAt]: the absolute timeline position a keyframe
     *  anchor maps to, or null if it falls outside the current trim window
     *  (head/tail-trimmed-out Keyframes are not shown — 剪映 behaviour). */
    fun keyframeTimelineUs(anchorUs: Long): Long? = if (isStill) {
        val t = timelineStartUs + anchorUs
        if (t in timelineStartUs..timelineEndUs) t else null
    } else {
        if (anchorUs < sourceInUs || anchorUs > effectiveSourceOutUs) {
            null
        } else {
            val s = if (speed > 0f) speed.toDouble() else 1.0
            timelineStartUs + ((anchorUs - sourceInUs) / s).toLong()
        }
    }

    /** Resolve the transform + opacity at keyframe-anchor [anchorUs] by linear
     *  interpolation with clamped boundaries — the same rule the core applies to
     *  a Property Curve (avf ADR-0033). With no Keyframes returns the static
     *  fields, so a non-animated clip is unchanged. */
    fun evalAt(anchorUs: Long): XfSnapshot {
        val ks = keyframes
        if (ks.isEmpty()) {
            return XfSnapshot(scale, translateX, translateY, rotationDeg, opacity)
        }
        val sorted = ks.sortedBy { it.atUs }
        val first = sorted.first()
        if (anchorUs <= first.atUs) return first.toSnapshot()
        val last = sorted.last()
        if (anchorUs >= last.atUs) return last.toSnapshot()
        for (i in 0 until sorted.size - 1) {
            val a = sorted[i]
            val b = sorted[i + 1]
            if (anchorUs in a.atUs..b.atUs) {
                val span = (b.atUs - a.atUs)
                val t = if (span <= 0L) 0f else (anchorUs - a.atUs).toFloat() / span.toFloat()
                return XfSnapshot(
                    lerp(a.scale, b.scale, t),
                    lerp(a.translateX, b.translateX, t),
                    lerp(a.translateY, b.translateY, t),
                    lerp(a.rotationDeg, b.rotationDeg, t),
                    lerp(a.opacity, b.opacity, t),
                )
            }
        }
        return last.toSnapshot()
    }

    companion object {
        /** Fallback clip length when a source duration is not yet known. */
        const val DEFAULT_CLIP_US = 5_000_000L
    }
}

private fun ClipKeyframe.toSnapshot() =
    XfSnapshot(scale, translateX, translateY, rotationDeg, opacity)

/**
 * One boundary Transition (剪映 转场, avf ADR-0029/0030): a two-input picture blend
 * straddling the shared boundary between an OUTGOING clip and the clip immediately
 * after it on ONE track. Keyed by the outgoing clip's id ([afterClipId]) rather than
 * a positional index so it survives trims / reorders; the engine resolves the id to
 * native's `after_clip_index` at add time. [name] is a Transition Definition name
 * (one of [com.example.audio_video_framework_demo.NativeEditor.availableTransitions],
 * e.g. "dissolve"); [durationUs] is the window width D straddling the boundary
 * (D/2 each side, no ripple). Duration legality (D ≤ 2·min(A,B), shared-clip fit) is
 * enforced by [TransitionMath] so a reconcile never trips native validation.
 */
data class ClipTransition(
    val afterClipId: String,
    val name: String,
    val durationUs: Long,
)

/**
 * An Effect Segment (特效段, CONTEXT.md — the host model of the engine's Effect
 * Segment): a source-less timeline block carrying one picked 特效 over a
 * `[startUs, startUs+durationUs)` range with a stable [id], applied at global
 * scope. NOT a Clip (no source / trim / Speed) — the 剪映 特效 lives on its own
 * Effect Lane, independent of any clip. [intensity] is the normalised 强度 slider
 * value [0,1]; [EffectCatalog] maps it to the effect's primary GLSL param at
 * engine time and drives the hot `setEffectSpanParam` path (avf ADR-0046).
 *
 * [laneIndex] is the Effect Lane this segment sits on (0 = topmost effect row).
 * Multiple lanes let effects that overlap in TIME stack visibly on separate rows
 * and be dragged across lanes (剪映 特效轨). Lane order IS the engine stacking
 * z-order: the top lane (index 0) is applied LAST in the shader chain, so it sits
 * on top of lower lanes (see [TimelineEngine] emit order + demo ADR-0009). Within
 * one lane, segments never overlap (they'd hide each other) — the reducer's
 * auto-lane placement guarantees that.
 */
data class EffectSegment(
    val id: String,
    val effectName: String,
    val startUs: Long,
    val durationUs: Long,
    val intensity: Float = 1f,
    val laneIndex: Int = 0,
) {
    val endUs: Long get() = startUs + durationUs

    /** Two segments overlap in time iff their `[start,end)` ranges intersect. */
    fun overlapsTime(other: EffectSegment): Boolean =
        startUs < other.endUs && other.startUs < endUs
}

data class EditTrack(
    val id: String,
    val kind: TrackKind,
    val clips: List<EditClip> = emptyList(),
    /** Boundary Transitions on this track, keyed by outgoing clip id (v1: main
     *  Video track only). Kept legal + orphan-free by [TransitionMath.reconcile]. */
    val transitions: List<ClipTransition> = emptyList(),
) {
    val sortedClips: List<EditClip> get() = clips.sortedBy { it.timelineStartUs }
    val endUs: Long get() = clips.maxOfOrNull { it.timelineEndUs } ?: 0L

    /** The Transition on the boundary after [clipId], if any. */
    fun transitionAfter(clipId: String): ClipTransition? =
        transitions.firstOrNull { it.afterClipId == clipId }
}

/**
 * The Timeline plus project-level properties (CONTEXT "Project Resolution",
 * "Composition Rate"). Immutable; all edits return a new instance.
 */
data class EditProject(
    val tracks: List<EditTrack> = emptyList(),
    /** Effect Segments (特效段, 剪映 画面特效) on the Effect Lanes — a flat list
     *  tagged by [EffectSegment.laneIndex]. Segments overlapping in time live on
     *  different lanes and stack; lane order = engine z-order (top lane on top,
     *  see [TimelineEngine]). Global scope; free X placement per lane. */
    val effectSegments: List<EffectSegment> = emptyList(),
    val projectFps: Int = 30,
    val projectWidth: Int = 720,
    val projectHeight: Int = 1280,
) {
    val durationUs: Long
        get() = tracks.maxOfOrNull { it.endUs } ?: 0L

    val isEmpty: Boolean get() = tracks.all { it.clips.isEmpty() } && effectSegments.isEmpty()

    fun findEffectSegment(id: String): EffectSegment? =
        effectSegments.firstOrNull { it.id == id }

    /** Number of Effect Lanes to render: one row per occupied lane, contiguous
     *  from 0. Empty → 0 rows (the Effect Lane band collapses). Uses max index+1
     *  so a gap left by a delete still shows its (now-empty) row until re-packed. */
    val effectLaneCount: Int
        get() = (effectSegments.maxOfOrNull { it.laneIndex } ?: -1) + 1

    fun effectSegmentsOnLane(lane: Int): List<EffectSegment> =
        effectSegments.filter { it.laneIndex == lane }

    /** Lowest lane index whose segments don't overlap [startUs,endUs) in time
     *  (剪映 auto-stack on add / cross-lane move). [excludeId] ignores the segment
     *  being moved. Returns a NEW lane index (== current count, capped at
     *  [MAX_EFFECT_LANES]-1) when every existing lane is occupied at that time. */
    fun lowestFreeEffectLane(startUs: Long, endUs: Long, excludeId: String? = null): Int {
        val probe = EffectSegment("", "", startUs, (endUs - startUs).coerceAtLeast(1L))
        var lane = 0
        while (lane < MAX_EFFECT_LANES) {
            val clash = effectSegments.any {
                it.laneIndex == lane && it.id != excludeId && it.overlapsTime(probe)
            }
            if (!clash) return lane
            lane++
        }
        return MAX_EFFECT_LANES - 1   // all full → pile onto the last lane
    }

    val mainVideoTrack: EditTrack?
        get() = tracks.firstOrNull { it.kind == TrackKind.Video }

    val textTracks: List<EditTrack> get() = tracks.filter { it.kind == TrackKind.Text }

    val overlayTracks: List<EditTrack> get() = tracks.filter { it.kind == TrackKind.Overlay }

    val allClips: List<EditClip> get() = tracks.flatMap { it.clips }

    fun findClip(clipId: String): EditClip? = allClips.firstOrNull { it.id == clipId }

    fun trackOf(clipId: String): EditTrack? =
        tracks.firstOrNull { t -> t.clips.any { it.id == clipId } }

    companion object {
        const val MAIN_VIDEO_TRACK = "track-0"
        const val TEXT_TRACK_PREFIX = "text-"
        const val OVERLAY_TRACK_PREFIX = "overlay-"
        /** 剪映 overlay-lane cap: a clip can be stacked/moved across at most this
         *  many text lanes; no new lane is created beyond it. */
        const val MAX_TEXT_LANES = 5
        /** 画中画 (Overlay) lane cap (ADR-0006). Lower than text: each video PiP
         *  lane costs ~3× MediaCodec decoders (ADR-0008), so cap to keep main +
         *  PiP video tracks within the device's hardware decoder budget. Image
         *  PiP uses the Image Pass (no decoder) and is not bound by this. */
        const val MAX_OVERLAY_LANES = 3
        /** 特效轨 cap (剪映 画面特效). Effects are GL shader passes chained per frame;
         *  cap the number of concurrently-stacked lanes to keep the per-frame
         *  fragment cost bounded. */
        const val MAX_EFFECT_LANES = 5
    }
}
