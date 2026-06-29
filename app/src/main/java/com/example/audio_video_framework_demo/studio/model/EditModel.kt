package com.example.audio_video_framework_demo.studio.model

import com.example.audio_video_framework_demo.EffectInstance
import com.example.audio_video_framework_demo.TextStyle

/**
 * The host-owned editable Timeline (ADR-0001, demo repo). An [EditProject] is an
 * immutable value that is the single source of truth for the Studio screen; the
 * native avf::Editor is rebuilt from it on each committed edit.
 *
 * Vocabulary follows avf/CONTEXT.md verbatim: Timeline / Track / Clip / Speed /
 * Reverse / Freeze / Layout / Text Clip. Times are microseconds (matching the
 * JNI add* overloads); transport converts to ms at the boundary.
 */

/** A layer in the Timeline. Audio is carried by Video clips, so v1 models only
 *  Video tracks (main media) and Text tracks (stacked text overlays). */
enum class TrackKind { Video, Text }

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
    val textStyle: TextStyle? = null,
    val textSizeFrac: Float = 0.08f,
    val textFillRgba: Long = 0xFFFFFFFFL,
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
) {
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
        get() = if (isStill) {
            stillDurationUs
        } else {
            val s = if (speed > 0f) speed.toDouble() else 1.0
            ((effectiveSourceOutUs - sourceInUs) / s).toLong().coerceAtLeast(1L)
        }

    val timelineEndUs: Long get() = timelineStartUs + timelineDurationUs

    companion object {
        /** Fallback clip length when a source duration is not yet known. */
        const val DEFAULT_CLIP_US = 5_000_000L
    }
}

data class EditTrack(
    val id: String,
    val kind: TrackKind,
    val clips: List<EditClip> = emptyList(),
) {
    val sortedClips: List<EditClip> get() = clips.sortedBy { it.timelineStartUs }
    val endUs: Long get() = clips.maxOfOrNull { it.timelineEndUs } ?: 0L
}

/**
 * The Timeline plus project-level properties (CONTEXT "Project Resolution",
 * "Composition Rate"). Immutable; all edits return a new instance.
 */
data class EditProject(
    val tracks: List<EditTrack> = emptyList(),
    val projectFps: Int = 30,
    val projectWidth: Int = 720,
    val projectHeight: Int = 1280,
) {
    val durationUs: Long
        get() = tracks.maxOfOrNull { it.endUs } ?: 0L

    val isEmpty: Boolean get() = tracks.all { it.clips.isEmpty() }

    val mainVideoTrack: EditTrack?
        get() = tracks.firstOrNull { it.kind == TrackKind.Video }

    val allClips: List<EditClip> get() = tracks.flatMap { it.clips }

    fun findClip(clipId: String): EditClip? = allClips.firstOrNull { it.id == clipId }

    fun trackOf(clipId: String): EditTrack? =
        tracks.firstOrNull { t -> t.clips.any { it.id == clipId } }

    companion object {
        const val MAIN_VIDEO_TRACK = "track-0"
        const val TEXT_TRACK_PREFIX = "text-"
    }
}
