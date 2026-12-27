package com.example.audio_video_framework_demo.studio

import com.example.audio_video_framework_demo.studio.model.EditProject
import com.example.audio_video_framework_demo.studio.model.TimelineGrid


/** A media file chosen for import (path already resolved by the picker).
 *  [width]/[height] are the DISPLAY pixel dimensions (rotation already applied);
 *  0 = unknown. They let the canvas draw a selection box that hugs the
 *  aspect-fitted picture (ADR-0003). */
data class ImportSource(
    val path: String,
    val durationUs: Long,
    val displayName: String,
    val width: Int = 0,
    val height: Int = 0,
    /** True when [path] is an image FILE: import as an Image Clip (CONTEXT
     *  "Image Clip") — a still on the main track holding the decoded picture for
     *  [durationUs] — rather than a streaming video clip. */
    val isImage: Boolean = false,
)

/**
 * Everything the Compose UI renders. Single immutable snapshot exposed as a
 * StateFlow by [StudioViewModel] (MVI, ADR-0001). [project] is the host-owned
 * Timeline; the rest is ephemeral UI state.
 */
data class StudioUiState(
    val project: EditProject = EditProject(),
    val selectedClipId: String? = null,
    /** Selected main-track Transition Boundary (剪映 转场): the boundary AFTER this
     *  outgoing clip id. Drives the 转场 panel; mutually exclusive with a clip
     *  selection. null = no boundary selected. */
    val selectedBoundaryId: String? = null,
    /** Selected Effect Segment (特效段, 剪映 画面特效) id. Drives the 特效 panel;
     *  mutually exclusive with a clip / boundary selection. null = none. */
    val selectedEffectId: String? = null,
    val playheadUs: Long = 0L,
    val durationUs: Long = 0L,
    val isPlaying: Boolean = false,
    /** A native rebuild is in flight; UI keeps the last frame, shows a spinner. */
    val isRebuilding: Boolean = false,
    /** Bottom-sheet tool id currently open (null = closed). */
    val activeTool: String? = null,
    /** Clip id the live text session is bound to (the selected clip being edited,
     *  or the fresh draft). The text field keys on THIS (not the selection) so
     *  「新建文本」 reliably clears the field for the next clip. null = no session. */
    val editingTextClipId: String? = null,
    /** Timeline zoom (CapCut px-per-second). */
    val pxPerSecond: Float = 80f,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val exporting: Boolean = false,
    val exportProgress: Float = 0f,
    /** The clip whose reversed rendition (倒放, avf ADR-0031) is materializing in
     *  the BACKGROUND, or null. Non-blocking (剪映「N个任务进行中」): the LIVE timeline
     *  stays forward and fully editable while this runs; a floating task pill shows
     *  [reverseProgress] with a cancel button and the clip auto-swaps to reversed
     *  when materialization finishes. */
    val reversingClipId: String? = null,
    /** Progress 0..1 of the background reverse task (drives the floating「倒放 X%」pill). */
    val reverseProgress: Float = 0f,
    /** Transient one-shot user message (toast); cleared via [EditorIntent.ConsumeMessage]. */
    val message: String? = null,
) {
    val selectedClip get() = selectedClipId?.let { project.findClip(it) }
    val gridPlayheadUs: Long
        get() = TimelineGrid.snapUs(playheadUs, project.projectFps.coerceAtLeast(1))
    /** The Transition currently on the selected boundary, if any (else the panel
     *  shows 无 / lets the user add one). */
    val selectedBoundaryTransition
        get() = selectedBoundaryId?.let { project.mainVideoTrack?.transitionAfter(it) }
    /** The selected Effect Segment, if any (drives the 特效 panel). */
    val selectedEffect get() = selectedEffectId?.let { project.findEffectSegment(it) }
    val hasContent: Boolean get() = !project.isEmpty
}

/**
 * The full UI command vocabulary. Project-mutating intents go through the pure
 * reducer + a debounced native rebuild; transport/selection/ui intents touch
 * only [StudioUiState].
 */
sealed interface EditorIntent {
    // --- project edits (commit -> rebuild) ---
    data class Import(val sources: List<ImportSource>) : EditorIntent
    /** 画中画 (ADR-0006): import video/image sources as OVERLAY clips — placed on
     *  an [com.example.audio_video_framework_demo.studio.model.TrackKind.Overlay]
     *  lane at the playhead, centered & scaled to 50%, then auto-selected — rather
     *  than appended to the gapless main track like [Import]. */
    data class ImportOverlay(val sources: List<ImportSource>) : EditorIntent
    object SplitAtPlayhead : EditorIntent
    /** Freeze (定格): insert a still of the frame under the playhead into the clip. */
    object FreezeAtPlayhead : EditorIntent
    object DeleteSelected : EditorIntent
    object DuplicateSelected : EditorIntent
    data class MoveSelected(val toTimelineUs: Long) : EditorIntent
    /** 长按换轨 (ADR-0005): move an overlay clip to another lane at an absolute
     *  timeline position. [targetTrackId] = null requests a NEW lane (the
     *  ViewModel mints a concrete id). A drop overlapping the target lane is a
     *  no-op. Released-on-drop only (one reconcile), like [MoveSelected]. */
    data class MoveClipToTrack(
        val clipId: String,
        val targetTrackId: String?,
        val toTimelineUs: Long,
    ) : EditorIntent
    data class TrimSelected(val newSourceInUs: Long, val newSourceOutUs: Long) : EditorIntent
    data class SetSpeedSelected(val speed: Float, val pitchFollow: Boolean) : EditorIntent
    /** Reverse (倒放, CONTEXT "Reverse" / avf ADR-0031): toggle the selected media
     *  clip between forward and backward playback. Turning it ON materializes the
     *  reversed rendition in the BACKGROUND (non-blocking「N个任务进行中」task, 剪映),
     *  then auto-swaps the preview to backward playback; turning it OFF is a plain
     *  commit back to the forward source. No-op on a still (Text / Image / Freeze). */
    object ReverseSelected : EditorIntent
    /** Cancel the in-flight background reverse task (剪映 任务面板的 ✕). */
    object CancelReverse : EditorIntent
    data class AddText(val text: String) : EditorIntent
    /** Open the text editing session BEFORE the first keystroke (text panel just
     *  appeared). Pre-builds the (empty) Text Clip + its track now so the
     *  structural reconcile (track count change, ~hundreds of ms: new VideoTrack
     *  open + pump warm) is paid while the panel animates in — the user's first
     *  keystroke is then a cheap in-place SetText instead of a full rebuild. */
    object TextSessionStart : EditorIntent
    /** Live per-keystroke text edit (剪映 输入即显示). Starts/continues an editing
     *  session: creates a Text Clip on the first keystroke (or edits the selected
     *  one), live-updates its content via a debounced warm Reconcile, and
     *  coalesces the whole session into ONE undo entry (closed by [TextInputDone]). */
    data class TextInput(val content: String) : EditorIntent
    /** End the current text editing session (panel closed / 完成 tapped): records
     *  the single undo entry, or drops the draft clip if it was left blank. */
    object TextInputDone : EditorIntent
    /** Apply a per-glyph entrance animation preset to the text clip currently
     *  being edited (剪映 文字→动画). [textAnim] == TextAnim() clears it (无). One
     *  discrete tap = one undo + a warm Reconcile. */
    data class SetTextAnimSelected(
        val textAnim: com.example.audio_video_framework_demo.TextAnim,
    ) : EditorIntent
    /** Live (剪映 实时预览) restyle of the text clip being edited while a control is
     *  dragged: streams the new look via a debounced warm Reconcile WITHOUT
     *  pushing undo. Lazily snapshots the pre-gesture project as the undo base on
     *  the first Live of a gesture; closed by [SetTextStyleCommit]. */
    data class SetTextStyleLive(
        val textStyle: com.example.audio_video_framework_demo.TextStyle,
    ) : EditorIntent
    /** Commit a restyle (slider released / a discrete swatch·switch tap): applies
     *  the final [textStyle] and collapses the whole gesture into ONE undo entry
     *  (base → final), then backfills the clip's measured box for the canvas. */
    data class SetTextStyleCommit(
        val textStyle: com.example.audio_video_framework_demo.TextStyle,
    ) : EditorIntent
    /** Set the Canvas Ratio (画布比例, CONTEXT.md) — reshape the Project Resolution
     *  to [width]×[height] (already resolved from the picked ratio, incl. 原始). One
     *  undo + a HOT canvas swap (setProjectResolution, no decoder reopen, no flash).
     *  Clips keep their normalized Layout; the picture re-fits into the new shape. */
    data class SetCanvasRatio(val width: Int, val height: Int) : EditorIntent
    object Undo : EditorIntent
    object Redo : EditorIntent

    // --- transport (no rebuild) ---
    object PlayPause : EditorIntent
    data class Seek(val toTimelineUs: Long, val interactive: Boolean) : EditorIntent
    data class StepFrames(val frames: Int) : EditorIntent

    // --- canvas direct manipulation (ADR-0003) ---
    /** Live transform of the selected clip during a drag — streamed straight to
     *  native (no project change, no rebuild) so the picture tracks the finger. */
    data class TransformLive(
        val scale: Float, val translateX: Float, val translateY: Float, val rotationDeg: Float,
    ) : EditorIntent
    /** Gesture end: persist the final transform. When the selected clip has NO
     *  Keyframes this writes the static transform WITHOUT a rebuild (the value is
     *  already live, ADR-0003). When it HAS Keyframes it writes/updates a grouped
     *  Keyframe at the playhead and warm-Reconciles (demo ADR-0004). One undo. */
    data class TransformCommit(
        val scale: Float, val translateX: Float, val translateY: Float, val rotationDeg: Float,
    ) : EditorIntent

    // --- keyframes (剪映 关键帧, demo ADR-0004) ---
    /** The ◆ button: add a grouped Keyframe at the playhead (snapshotting the
     *  current pose) when none sits there, else delete the one at the playhead. */
    object ToggleKeyframe : EditorIntent
    /** Remove ALL of the selected clip's Keyframes (pins the last animated pose
     *  as the static transform so the picture doesn't snap). */
    object ClearKeyframes : EditorIntent
    /** Opacity slider commit. With Keyframes → writes/updates the playhead
     *  Keyframe's opacity; without → sets the clip's static opacity. */
    data class SetOpacitySelected(val opacity: Float) : EditorIntent

    // --- transitions (剪映 转场, avf ADR-0029/0030) ---
    /** Select the main-track Transition Boundary AFTER [afterClipId] (null clears);
     *  opens the 转场 panel and clears any clip selection. */
    data class SelectBoundary(val afterClipId: String?) : EditorIntent
    /** Set/replace ([name] != null) or remove ([name] == null → 无) the Transition
     *  on the currently selected boundary. One tap = one undo + warm reconcile. */
    data class SetTransitionSelected(val name: String?, val durationUs: Long) : EditorIntent
    /** Apply one Transition to EVERY main-track internal boundary (剪映 应用到全部). */
    data class ApplyTransitionToAll(val name: String, val durationUs: Long) : EditorIntent
    /** Live duration drag on the selected boundary's Transition (剪映 转场时长 跟手):
     *  no undo, a native hot path streams the new window width per slider-move.
     *  Snapshots the pre-drag project on the first Live; closed by
     *  [SetTransitionDurationCommit]. No-op if the boundary has no transition. */
    data class SetTransitionDurationLive(val durationUs: Long) : EditorIntent
    /** Commit a transition-duration drag (slider released): collapse the gesture
     *  into ONE undo (base→final), persist, then play the window once (剪映 松手播一遍). */
    data class SetTransitionDurationCommit(val durationUs: Long) : EditorIntent

    // --- effect segments (特效段, 剪映 画面特效, avf ADR-0046 / demo ADR-0009) ---
    /** Drop a new Effect Segment for [effectName] at the playhead (default 3s),
     *  global scope; auto-selects it and opens the 特效 panel. One undo + reconcile. */
    data class AddEffectAtPlayhead(val effectName: String) : EditorIntent
    /** Select the Effect Segment [id] (null clears); opens the 特效 panel and
     *  clears any clip / boundary selection (mutually exclusive). */
    data class SelectEffect(val id: String?) : EditorIntent
    /** Swap the selected Effect Segment's effect (换特效); resets 强度 to the new
     *  effect's default. One tap = one undo + warm reconcile. */
    data class SetEffectSelected(val effectName: String) : EditorIntent
    /** Move the selected Effect Segment to an absolute timeline start. */
    /** Move the selected Effect Segment to [toStartUs] on Effect Lane [toLane]
     *  (剪映 拖动 / 长按跨轨移动). One undo + reconcile. */
    data class MoveSelectedEffect(val toStartUs: Long, val toLane: Int) : EditorIntent
    /** Re-trim the selected Effect Segment (drag either edge). */
    data class TrimSelectedEffect(val newStartUs: Long, val newDurationUs: Long) : EditorIntent
    /** Live 强度 drag (剪映 跟手): no undo, the engine's hot setEffectSpanParam
     *  streams the value per move (avf ADR-0046). Snapshots the pre-drag project on
     *  the first Live; closed by [SetEffectIntensityCommit]. */
    data class SetEffectIntensityLive(val intensity: Float) : EditorIntent
    /** Commit a 强度 drag (slider released): collapse the gesture into ONE undo
     *  (base → final). The value is already live via the hot path — no rebuild. */
    data class SetEffectIntensityCommit(val intensity: Float) : EditorIntent
    /** Delete the selected Effect Segment (特效→删除). */
    object DeleteSelectedEffect : EditorIntent
    /** Duplicate the selected Effect Segment (特效→复制): contiguous copy after it,
     *  which becomes the new selection. One undo + reconcile. */
    object DuplicateSelectedEffect : EditorIntent
    /** Split the selected Effect Segment at the playhead (特效→分割). No-op if the
     *  playhead isn't strictly inside or a half would be below the min length. */
    object SplitSelectedEffect : EditorIntent

    // --- selection / ui-only ---
    data class Select(val clipId: String?) : EditorIntent
    data class SelectTool(val toolId: String?) : EditorIntent
    data class SetZoom(val pxPerSecond: Float) : EditorIntent

    // Report the timeline's currently VISIBLE range + zoom so the engine fills
    // each track's Filmstrip Cache at the matching Thumbnail Ladder rung
    // (ADR-0044 / avf ADR-0044). Fill-only; the Timeline debounces pan/zoom
    // before emitting this.
    data class SetFilmstripView(
        val visibleLoUs: Long,
        val visibleHiUs: Long,
        val pxPerSecond: Float,
    ) : EditorIntent

    // Set the Filmstrip Anchor (playhead timeline-time, microseconds) for
    // double-buffer target [k] (0/1) — the engine tiles that renderer's band around
    // it and reports back when presented, so the host swaps a background-prepared
    // band in flash-free (ADR-0044 double-buffer). Distinct from SetFilmstripView,
    // which is debounced and only steers FILL coverage.
    data class SetFilmstripAnchor(val target: Int, val centerUs: Long) : EditorIntent

    // Attach / detach Filmstrip Surface [target] (0/1) (ADR-0044 double-buffer) — one
    // of two engine output windows over the timeline's video band where thumbnails
    // are drawn. null on Compose surface destroyed.
    data class SetFilmstripSurface(
        val target: Int,
        val surface: android.view.Surface?,
    ) : EditorIntent

    // Declare the Overlay Filmstrip Band lane rows (ADR-0044 addendum): the single
    // Overlay band (targets 2/3) tiles each overlay track's thumbnails into its row
    // [ys[i], ys[i]+hs[i]) (Overlay-Surface px). Parallel arrays, index-aligned by
    // [trackIds]. Re-emitted on vertical scroll / lane add-remove.
    // Value semantics on purpose: List (not Array) so this data class's
    // equals/hashCode compare by content, not reference (an Array would break both).
    data class SetFilmstripOverlayLayout(
        val trackIds: List<String>,
        val ys: List<Float>,
        val hs: List<Float>,
    ) : EditorIntent

    // Push a live, uncommitted trim PREVIEW for [clipId] while a trim handle is being
    // dragged so the Filmstrip band FOLLOWS the finger (剪映 跟手, ADR-0044 addendum):
    // shrinking hides trimmed thumbnails, extending reveals the newly-exposed source.
    // Values in microseconds; [sourceOutUs]/[stillDurationUs] < 0 = none. [active] =
    // false clears it; the commit that ends the drag reconciles and clears it too.
    data class SetFilmstripTrim(
        val clipId: String,
        val active: Boolean,
        val startUs: Long,
        val sourceInUs: Long,
        val sourceOutUs: Long,
        val stillDurationUs: Long,
        val speed: Double,
    ) : EditorIntent

    // --- export / misc ---
    object Export : EditorIntent
    object ConsumeMessage : EditorIntent
}
