package com.example.audio_video_framework_demo.studio.ui

import android.graphics.Paint
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.audio_video_framework_demo.studio.EditorIntent
import com.example.audio_video_framework_demo.studio.StudioUiState
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.EditTrack
import com.example.audio_video_framework_demo.studio.model.TrackKind
import com.example.audio_video_framework_demo.studio.model.isOverlayLane
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val RulerH = 26.dp
// 剪映: a slimmer main-video strip so the overlay (text) lanes below it get real
// estate — the old 58dp strip left almost no room under one text lane, making it
// hard to drag a text clip down to another lane / a new lane.
private val VideoH = 44.dp
private val TextRowH = 32.dp
private val HandleW = 18.dp
private val LaneGap = 6.dp
// Vertical gap between stacked text lanes — shared by drawing, hit-testing and
// drop resolution so a finger's Y maps to exactly the lane it's over.
private const val LANE_GAP_PX = 3f
// How many text lanes fit in the (fixed-height) timeline viewport at once. The
// timeline height stays constant regardless of the live track count (a growing
// height would resize the preview) — extra lanes are reached by scrolling the
// region BELOW the pinned main-video strip (剪映). 2.x rows are visible.
private const val TEXT_LANES_SHOWN = 3
// 剪映 overlay-lane cap (shared with the model/ViewModel): a clip can be moved/
// stacked across up to this many text lanes; at the cap no "new lane" drop target
// is offered.
private const val MAX_TEXT_LANES = com.example.audio_video_framework_demo.studio.model.EditProject.MAX_TEXT_LANES
// 画中画 (ADR-0006) lane cap, independent of text lanes; media drops can mint up
// to this many Overlay lanes.
private const val MAX_OVERLAY_LANES = com.example.audio_video_framework_demo.studio.model.EditProject.MAX_OVERLAY_LANES

/**
 * 剪映-model Timeline: a fixed center playhead with content that scrolls under it
 * (drag = seek, pinch = zoom px/s). Tap selects a Clip; the selected Clip shows
 * draggable trim handles + a move body. Thumbnails are placeholders (UI-only,
 * ADR-0001 — backend filmstrip pending), drawn via [ThumbnailProvider].
 */
@Composable
fun Timeline(
    state: StudioUiState,
    onIntent: (EditorIntent) -> Unit,
    modifier: Modifier = Modifier,
    thumbnails: ThumbnailProvider = PlaceholderThumbnails,
) {
    val density = LocalDensity.current
    val pps = state.pxPerSecond
    val pxPerUs = pps / 1_000_000f
    val playheadUs = state.playheadUs
    // All overlay lanes (text + 画中画 media), in project (creation) order. Both
    // are free-positioned, stacked, cross-lane draggable, lane-capped (ADR-0006);
    // only the main Video track is pinned/gapless and excluded here.
    val overlayLanes = remember(state.project) { state.project.tracks.filter { it.kind.isOverlayLane } }

    // Latest values for gesture callbacks, so the scrub/zoom pointerInput does NOT
    // restart mid-drag (keying it on playhead/pps would cancel the live gesture
    // and the preview would only move one frame). Read .value inside callbacks.
    val playheadState = rememberUpdatedState(state.playheadUs)
    val ppsState = rememberUpdatedState(pps)
    val durationState = rememberUpdatedState(state.durationUs)
    // Fresh values for the single scrub/move arbiter (keyed on Unit so the live
    // gesture never restarts mid-drag).
    val tracksState = rememberUpdatedState(state.project.tracks)
    val overlayLanesState = rememberUpdatedState(overlayLanes)
    val selectedClipState = rememberUpdatedState(state.selectedClip)

    // Live gesture previews (committed on release so the canvas stays cheap).
    var dragOffsetPx by remember { mutableStateOf(0f) }
    var dragY by remember { mutableStateOf(0f) }          // vertical move accum (cross-lane)
    var draggingId by remember { mutableStateOf<String?>(null) } // clip lifted for a move
    var dragPointerY by remember { mutableStateOf(0f) }    // live finger Y for drop highlight
    var dragClipTopPx by remember { mutableStateOf(0f) }   // lifted clip's lane top at lift (screen)
    var trimLeftPx by remember { mutableStateOf(0f) }
    var trimRightPx by remember { mutableStateOf(0f) }
    // Vertical scroll of the region BELOW the pinned video strip (audio + text
    // overlay lanes). Lets up to MAX_TEXT_LANES lanes live in the fixed-height
    // viewport, reached by a vertical swipe or by auto-scroll while dragging a
    // clip toward an edge (剪映).
    var laneScrollPx by remember { mutableStateOf(0f) }

    // Scrub fling (剪映-style inertial timeline scroll): on a flick release the
    // playhead keeps seeking with decaying velocity instead of stopping dead
    // (drag was 1:1 finger→seek, which felt like it "滑不远"). A fresh touch-down
    // cancels the running fling (tap-to-stop), like 剪映.
    val flingScope = rememberCoroutineScope()
    val flingDecay = rememberSplineBasedDecay<Float>()
    var flingJob by remember { mutableStateOf<Job?>(null) }

    val haptic = LocalHapticFeedback.current

    // FIXED height (剪映): ruler + video + audio + room for TEXT_LANES_SHOWN text
    // lanes (the last doubling as the reachable "drop here for a NEW lane" zone,
    // ADR-0005). It must NOT grow with the actual track count — opening the text
    // tool pre-creates a draft text track, and a height that grew with it would
    // shrink the (weight) preview above ("点文字画布缩小一点"). Beyond the shown
    // lanes content just clips; typical projects use 1–2 overlay lanes.
    val laneStep = TextRowH + with(density) { LANE_GAP_PX.toDp() }
    val timelineH = RulerH + VideoH + LaneGap + laneStep * TEXT_LANES_SHOWN + 6.dp

    // Vertical scroll model for the below-video region. All heights are constant
    // (fixed dp × stable density) EXCEPT the content height, which grows with the
    // live lane count; only `maxScroll` therefore needs a live updated-state for
    // the Unit-keyed gesture arbiter.
    val laneStepPx = with(density) { TextRowH.toPx() } + LANE_GAP_PX
    val scrollTopPx = with(density) { RulerH.toPx() + VideoH.toPx() }   // below pinned video
    val timelineHpx = with(density) { timelineH.toPx() }
    val viewportH = timelineHpx - scrollTopPx
    val nLanes = overlayLanes.size
    // One extra row of scroll room for the "drop here = new lane" zone, offered
    // while EITHER family (text / 画中画) is still below its own cap.
    val textCount = overlayLanes.count { it.kind == TrackKind.Text }
    val overlayCount = overlayLanes.count { it.kind == TrackKind.Overlay }
    val newLaneSlots = if (textCount < MAX_TEXT_LANES || overlayCount < MAX_OVERLAY_LANES) 1 else 0
    val contentH = with(density) { LaneGap.toPx() } + (nLanes + newLaneSlots) * laneStepPx
    val maxScroll = (contentH - viewportH).coerceAtLeast(0f)
    val scrollY = laneScrollPx.coerceIn(0f, maxScroll)
    val maxScrollState = rememberUpdatedState(maxScroll)

    BoxWithConstraints(modifier.height(timelineH)) {
        val widthPx = with(density) { maxWidth.toPx() }
        val centerX = widthPx / 2f
        val rulerPx = with(density) { RulerH.toPx() }
        val videoTop = rulerPx
        val videoPx = with(density) { VideoH.toPx() }
        // Overlay lanes (text / 画中画) sit directly under the pinned main-video
        // band (剪映: the main track shows ONLY thumbnails; there is no permanent
        // audio lane glued under it — audio becomes its own track only after 音频
        // 分离). This also removes the second Compose layer that visibly desynced
        // from the engine's thumbnail surface during a scrub (#3).
        val textTop = videoTop + videoPx + with(density) { LaneGap.toPx() }
        val textRowPx = with(density) { TextRowH.toPx() }
        val textTopScreen = textTop - scrollY

        // Report the VISIBLE timeline range + zoom to the engine so it fills each
        // track's Filmstrip Cache at the matching Thumbnail Ladder rung (ADR-0044).
        // Fixed-center model: the window is playhead ± the on-screen half-widths.
        // Debounced (120ms): keying on playhead/pps/width relaunches on every
        // scrub/zoom tick and the delay coalesces the burst into one report.
        if (widthPx > 0f && pxPerUs > 0f) {
            LaunchedEffect(playheadUs, pps, widthPx) {
                kotlinx.coroutines.delay(120L)
                val leftUs = (centerX / pxPerUs).toLong()
                val rightUs = ((widthPx - centerX) / pxPerUs).toLong()
                val loUs = (playheadUs - leftUs).coerceAtLeast(0L)
                val hiUs = playheadUs + rightUs
                onIntent(EditorIntent.SetFilmstripView(loUs, hiUs, pps))
            }
        }

        // Push the Filmstrip render center immediately (un-debounced) on every
        // playhead change (ADR-0044): the engine locks the strip to this, so it
        // tracks the ruler with zero latency during a scrub. Cheap synchronous
        // hop (VM → JNI → Compositor mutex); the debounced view above only steers
        // which range gets FILLED.
        LaunchedEffect(playheadUs) {
            onIntent(EditorIntent.SetFilmstripCenter(playheadUs))
        }

        fun usToX(us: Long) = centerX + (us - playheadUs) * pxPerUs

        // Filmstrip Surface (ADR-0044): the engine's SECOND GL output window, laid
        // over the main-video band. setZOrderOnTop(true) composites it ABOVE the
        // Canvas clip fills (so engine-drawn thumbnails are visible), while the
        // Canvas — added AFTER this in the Box — keeps ALL pointer input, so the
        // timeline scrub/zoom/move gestures are unaffected. v1 clears a debug
        // colour to prove the host Surface → engine GL → present pipeline.
        FilmstripSurface(
            onIntent = onIntent,
            modifier = Modifier
                .offset { IntOffset(0, videoTop.roundToInt()) }
                .fillMaxWidth()
                .height(VideoH),
        )

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                // SINGLE gesture arbiter for the whole timeline (no overlapping
                // gesture regions, so behaviour is deterministic everywhere):
                //   • pinch                       -> zoom (px/s)
                //   • drag                        -> scrub (seek), committed on release
                //   • press-hold ANY clip, lift, then drag -> move that clip
                // The move branch is entered when the touch lands on a clip and the
                // finger stays still past the long-press timeout (haptic "pop" on
                // lift); any earlier movement is a scrub, so a clip under the centre
                // playhead never blocks scrubbing, and an early release is a tap.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        // Tap-to-stop: a new touch halts an in-flight scrub fling.
                        flingJob?.cancel()
                        flingJob = null
                        val pxPerUs0 = ppsState.value / 1_000_000f
                        val downUs = playheadState.value + ((down.position.x - centerX) / pxPerUs0).toLong()
                        val hit = hitTest(
                            tracksState.value, downUs, down.position.y,
                            videoTop, videoPx, textTop - laneScrollPx, textRowPx, overlayLanesState.value,
                        )

                        var moveMode = false
                        if (hit != null) {
                            // Hold still past the long-press timeout to LIFT the clip
                            // (move); movement before that is a scrub; an early release
                            // is a tap (the tap detector selects). 剪映 grabs ANY clip
                            // directly — no need to tap-select it first, which is why
                            // the old "must be already selected" gate felt like the
                            // clip "移不动".
                            // true = moved first (scrub) · false = released (tap) ·
                            // null = held still past timeout (move).
                            val sloped = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                while (true) {
                                    val e = awaitPointerEvent()
                                    val ch = e.changes.firstOrNull { it.id == down.id }
                                        ?: return@withTimeoutOrNull false
                                    if (!ch.pressed) return@withTimeoutOrNull false
                                    if ((ch.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                        return@withTimeoutOrNull true
                                    }
                                }
                                @Suppress("UNREACHABLE_CODE") false
                            }
                            if (sloped == false) return@awaitEachGesture  // tap: selection handled separately
                            moveMode = sloped == null
                        }

                        if (moveMode && hit != null) {
                            // Lift: select + haptic "pop", then the clip block tracks
                            // the finger (X always, Y for cross-lane stills) so the move
                            // is visible — the old code only nudged the trim handles,
                            // leaving the clip itself frozen ("没有剪映那种感觉").
                            onIntent(EditorIntent.Select(hit.id))
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            draggingId = hit.id
                            dragPointerY = down.position.y
                            // Cross-lane drag + auto-scroll apply to clips on an
                            // OVERLAY lane (text or 画中画 media) — NOT the pinned main
                            // video track (it stays a gapless horizontal spine).
                            val hitOverlay = tracksState.value
                                .firstOrNull { t -> t.clips.any { it.id == hit.id } }?.kind?.isOverlayLane == true
                            // Anchor the lifted clip to the finger (screen), captured
                            // once at lift so it stays under the finger even while the
                            // lanes auto-scroll beneath it (剪映).
                            val srcIdx = overlayLanesState.value.indexOfFirst { t -> t.clips.any { it.id == hit.id } }
                            dragClipTopPx = if (srcIdx >= 0) (textTop - laneScrollPx) + srcIdx * laneStepPx
                                else down.position.y - textRowPx / 2f
                            var pressed = true
                            while (pressed) {
                                // Poll on a ~16ms timeout so edge auto-scroll keeps
                                // running even when the finger is held still at an edge.
                                val e = withTimeoutOrNull(16L) { awaitPointerEvent() }
                                if (e != null) {
                                    val pan = e.calculatePan()
                                    if (pan.x != 0f || pan.y != 0f) {
                                        dragOffsetPx += pan.x
                                        dragY += pan.y
                                        dragPointerY = down.position.y + dragY
                                        e.changes.forEach { if (it.positionChanged()) it.consume() }
                                    }
                                    pressed = e.changes.any { it.pressed }
                                }
                                // Edge auto-scroll (overlay clips only): drag toward the
                                // top/bottom of the scroll viewport to reveal more lanes.
                                if (hitOverlay) {
                                    val edge = laneStepPx * 0.7f
                                    val ms = maxScrollState.value
                                    val d = when {
                                        dragPointerY < scrollTopPx + edge && laneScrollPx > 0f -> -laneStepPx * 0.18f
                                        dragPointerY > timelineHpx - edge && laneScrollPx < ms -> laneStepPx * 0.18f
                                        else -> 0f
                                    }
                                    if (d != 0f) laneScrollPx = (laneScrollPx + d).coerceIn(0f, ms)
                                }
                            }
                            val newStartUs = (hit.timelineStartUs + (dragOffsetPx / pxPerUs0).toLong()).coerceAtLeast(0L)
                            // 长按换轨 (ADR-0005/0006): clips on an overlay lane (text /
                            // 画中画 media) cross lanes; the main video track stays a
                            // gapless spine (horizontal move only).
                            if (hitOverlay) {
                                val finalY = dragPointerY
                                val srcId = tracksState.value.firstOrNull { t -> t.clips.any { it.id == hit.id } }?.id
                                // Map the finger to a lane in the CURRENT scroll position.
                                // Kind-aware: a media clip only lands on Overlay lanes,
                                // a text clip only on Text lanes (ADR-0006 互不混拖).
                                val drop = resolveDrop(finalY, textTop - laneScrollPx, textRowPx, overlayLanesState.value, hit.isText)
                                when {
                                    drop.newLane ->
                                        onIntent(EditorIntent.MoveClipToTrack(hit.id, null, newStartUs))
                                    drop.trackId != null && drop.trackId != srcId ->
                                        onIntent(EditorIntent.MoveClipToTrack(hit.id, drop.trackId, newStartUs))
                                    else ->
                                        onIntent(EditorIntent.MoveSelected(newStartUs))
                                }
                            } else {
                                onIntent(EditorIntent.MoveSelected(newStartUs))
                            }
                            draggingId = null
                            dragOffsetPx = 0f
                            dragY = 0f
                        } else {
                            var liveUs = playheadState.value
                            var moved = false
                            var zoomed = false   // a pinch happened → no scrub fling
                            // Velocity of the horizontal scrub, sampled from the primary
                            // pointer, to seed the release fling (剪映 inertial scroll).
                            val velocityTracker = VelocityTracker()
                            // Axis lock: below the pinned video strip a vertical-dominant
                            // swipe scrolls the overlay lanes; otherwise the gesture seeks
                            // (horizontal pan) or zooms (pinch). 剪映 上下滑动切轨.
                            val canScroll = down.position.y >= scrollTopPx
                            var axis = 0    // 0 undecided · 1 seek/zoom · 2 lane-scroll
                            var accX = 0f
                            var accY = 0f
                            var pressed = true
                            while (pressed) {
                                val event = awaitPointerEvent()
                                val zoom = event.calculateZoom()
                                if (zoom != 1f) {
                                    axis = 1
                                    zoomed = true
                                    onIntent(EditorIntent.SetZoom((ppsState.value * zoom).coerceIn(20f, 320f)))
                                }
                                val pan = event.calculatePan()
                                if (axis == 0 && (pan.x != 0f || pan.y != 0f)) {
                                    accX += pan.x
                                    accY += pan.y
                                    if (kotlin.math.abs(accX) > viewConfiguration.touchSlop ||
                                        kotlin.math.abs(accY) > viewConfiguration.touchSlop) {
                                        axis = if (canScroll && kotlin.math.abs(accY) > kotlin.math.abs(accX)) 2 else 1
                                    }
                                }
                                if (axis == 2) {
                                    if (pan.y != 0f) {
                                        laneScrollPx = (laneScrollPx - pan.y).coerceIn(0f, maxScrollState.value)
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    }
                                } else {
                                    val panX = pan.x
                                    if (panX != 0f) {
                                        val curPxPerUs = ppsState.value / 1_000_000f
                                        liveUs = (liveUs - (panX / curPxPerUs).toLong())
                                            .coerceIn(0L, durationState.value.coerceAtLeast(0L))
                                        onIntent(EditorIntent.Seek(liveUs, interactive = true))
                                        moved = true
                                        val pc = event.changes.firstOrNull { it.id == down.id }
                                            ?: event.changes.firstOrNull { it.pressed }
                                        if (pc != null) velocityTracker.addPosition(pc.uptimeMillis, pc.position)
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    }
                                }
                                pressed = event.changes.any { it.pressed }
                            }
                            if (moved) {
                                // 剪映-style fling: keep seeking with decaying velocity so a
                                // flick travels far. Only for a horizontal scrub (not a
                                // pinch), and only above a small threshold so a slow release
                                // still lands crisply. The animation emits interactive seeks
                                // and commits a final discrete seek when it settles / a new
                                // touch cancels it.
                                val velX = if (zoomed) 0f else velocityTracker.calculateVelocity().x
                                if (kotlin.math.abs(velX) > 80f) {
                                    val durUs = durationState.value.coerceAtLeast(0L)
                                    flingJob?.cancel()
                                    flingJob = flingScope.launch {
                                        var settledUs = liveUs
                                        var last = 0f
                                        try {
                                            AnimationState(
                                                initialValue = 0f,
                                                initialVelocity = velX,
                                            ).animateDecay(flingDecay) {
                                                val delta = value - last
                                                last = value
                                                val curPxPerUs = ppsState.value / 1_000_000f
                                                val next = (settledUs - (delta / curPxPerUs).toLong())
                                                    .coerceIn(0L, durUs)
                                                settledUs = next
                                                onIntent(EditorIntent.Seek(next, interactive = true))
                                                if (next <= 0L || next >= durUs) cancelAnimation()
                                            }
                                        } finally {
                                            onIntent(EditorIntent.Seek(settledUs, interactive = false))
                                        }
                                    }
                                } else {
                                    onIntent(EditorIntent.Seek(liveUs, interactive = false))
                                }
                            }
                        }
                    }
                }
                .pointerInput(state.project) {
                    detectTapGestures(
                        onTap = { pos ->
                            val pxPerUs0 = ppsState.value / 1_000_000f
                            val tappedUs = playheadState.value + ((pos.x - centerX) / pxPerUs0).toLong()
                            // Text lanes are scrolled; map the tap to their current
                            // on-screen position (video region is pinned).
                            val tTop = textTop - laneScrollPx.coerceIn(0f, maxScrollState.value)
                            // A tap on a Keyframe diamond of the SELECTED clip seeks
                            // to it (so it can be edited / deleted); else it selects.
                            val sel = selectedClipState.value
                            val kfHit = sel?.let { s ->
                                val (rowTop, rowH) = rowOf(s, state.project.trackOf(s.id), videoTop, videoPx, tTop, textRowPx, overlayLanes)
                                if (pos.y in rowTop..(rowTop + rowH)) {
                                    val tolUs = (14f / pxPerUs0).toLong()
                                    s.keyframes.mapNotNull { s.keyframeTimelineUs(it.atUs) }
                                        .minByOrNull { kotlin.math.abs(it - tappedUs) }
                                        ?.takeIf { kotlin.math.abs(it - tappedUs) <= tolUs }
                                } else {
                                    null
                                }
                            }
                            if (kfHit != null) {
                                onIntent(EditorIntent.Seek(kfHit, interactive = false))
                            } else {
                                val hit = hitTest(state.project.tracks, tappedUs, pos.y, videoTop, videoPx, tTop, textRowPx, overlayLanes)
                                onIntent(EditorIntent.Select(hit?.id))
                            }
                        },
                    )
                },
        ) {
            drawRuler(this, centerX, playheadUs, pxPerUs, rulerPx, density)

            val dragging = draggingId
            val selTrackKind = state.selectedClip?.let { state.project.trackOf(it.id)?.kind }

            // Keyframe diamonds for the SELECTED clip at [rowTop,rowH] (剪映 关键帧).
            fun DrawScope.drawSelKeyframes(sel: EditClip, rowTop: Float, rowH: Float) {
                val cy = rowTop + rowH - 9f
                val playGrid = run {
                    val f = 1_000_000L / state.project.projectFps.coerceAtLeast(1)
                    (playheadUs / f) * f
                }
                for (k in sel.keyframes) {
                    val t = sel.keyframeTimelineUs(k.atUs) ?: continue
                    val onPlayhead = kotlin.math.abs(t - playGrid) <=
                        (1_000_000L / state.project.projectFps.coerceAtLeast(1)) / 2 + 1
                    drawKeyframeDiamond(this, usToX(t), cy, onPlayhead)
                }
            }

            // PINNED main-video strip (audio + overlay lanes scroll below it, 剪映).
            state.project.mainVideoTrack?.let { vt ->
                for (clip in vt.sortedClips) {
                    val dx = if (clip.id == dragging) dragOffsetPx else 0f
                    drawClipBlock(this, clip, usToX(clip.timelineStartUs) + dx, clip.timelineDurationUs * pxPerUs, videoTop, videoPx, state.selectedClipId == clip.id, thumbnails, engineOwnsThumbs = true)
                }
            }
            if (selTrackKind == TrackKind.Video) {
                state.selectedClip?.let { drawSelKeyframes(it, videoTop, videoPx) }
            }

            // SCROLLABLE region below the video strip (audio mirror + text lanes),
            // clipped to the viewport so scrolled content never paints over video.
            clipRect(left = 0f, top = scrollTopPx, right = size.width, bottom = size.height) {
                // Drop-target highlight under the lifted overlay clip.
                if (dragging != null && state.project.trackOf(dragging)?.kind?.isOverlayLane == true) {
                    val draggedIsText = state.project.findClip(dragging)?.isText == true
                    val drop = resolveDrop(dragPointerY, textTopScreen, textRowPx, overlayLanes, draggedIsText)
                    val hlTop = when {
                        drop.newLane -> textTopScreen + overlayLanes.size * (textRowPx + LANE_GAP_PX)
                        drop.trackId != null ->
                            textTopScreen + overlayLanes.indexOfFirst { it.id == drop.trackId }.coerceAtLeast(0) * (textRowPx + LANE_GAP_PX)
                        else -> null
                    }
                    if (hlTop != null) {
                        drawRoundRectCompat(StudioColors.Accent.copy(alpha = 0.18f), 0f, hlTop, size.width, textRowPx, 6f)
                        drawRoundRectCompat(StudioColors.Accent.copy(alpha = 0.7f), 1.5f, hlTop, size.width - 3f, textRowPx, 6f, fill = false, stroke = 2f)
                    }
                }
                // Overlay lanes (text + 画中画 media). The lifted clip is anchored to
                // the finger (dragClipTopPx + dragY) so it stays under the finger
                // while the lanes auto-scroll beneath it. Media lanes draw as a
                // thumbnail strip (剪映), text lanes as a flat text block.
                overlayLanes.forEachIndexed { i, tt ->
                    val top = textTopScreen + i * (textRowPx + LANE_GAP_PX)
                    for (clip in tt.sortedClips) {
                        val isDragging = clip.id == dragging
                        val dx = if (isDragging) dragOffsetPx else 0f
                        val drawTop = if (isDragging) dragClipTopPx + dragY else top
                        val leftX = usToX(clip.timelineStartUs) + dx
                        val w = clip.timelineDurationUs * pxPerUs
                        if (tt.kind == TrackKind.Text) {
                            drawTextClipBlock(this, clip, leftX, w, drawTop, textRowPx, state.selectedClipId == clip.id)
                        } else {
                            drawClipBlock(this, clip, leftX, w, drawTop, textRowPx, state.selectedClipId == clip.id, thumbnails)
                        }
                    }
                }
                if (selTrackKind != null && selTrackKind != TrackKind.Video) {
                    state.selectedClip?.let { sel ->
                        val (rowTop, rowH) = rowOf(sel, state.project.trackOf(sel.id), videoTop, videoPx, textTopScreen, textRowPx, overlayLanes)
                        drawSelKeyframes(sel, rowTop, rowH)
                    }
                }
            }

            // Fixed center playhead (pinned, on top of everything).
            drawRect(
                color = StudioColors.Playhead,
                topLeft = Offset(centerX - 1.5f, 0f),
                size = Size(3f, size.height),
            )
        }

        // --- Selected-clip overlays: trim handles ---
        // Hidden while a move drag is live (draggingId != null): the clip block is
        // following the finger on the Canvas, so handles pinned to its old lane/x
        // would only confuse.
        val sel = state.selectedClip
        if (sel != null && draggingId == null) {
            val track = state.project.trackOf(sel.id)
            val (rowTop, rowH) = rowOf(sel, track, videoTop, videoPx, textTopScreen, textRowPx, overlayLanes)
            val baseLeft = usToX(sel.timelineStartUs)
            val baseW = sel.timelineDurationUs * pxPerUs
            val handleWpx = with(density) { HandleW.toPx() }

            val left = baseLeft + dragOffsetPx + trimLeftPx
            val width = (baseW + trimRightPx - trimLeftPx).coerceAtLeast(handleWpx)

            // Clip move is handled by the single timeline gesture arbiter above
            // (press-hold the selected clip, then drag), so there is NO overlapping
            // move-body Box here — that overlap was what made scrubbing flaky.
            // Only the small edge trim handles remain as their own gesture regions.

            // Left trim handle.
            Box(
                Modifier
                    .offset { IntOffset((left - handleWpx).roundToInt(), rowTop.roundToInt()) }
                    .size(with(density) { HandleW }, with(density) { rowH.toDp() })
                    .clip(RoundedCornerShape(4.dp))
                    .background(StudioColors.Accent)
                    .pointerInput(sel.id, pps) {
                        detectDragGestures(
                            onDragEnd = {
                                commitLeftTrim(sel, trimLeftPx, pxPerUs, onIntent)
                                trimLeftPx = 0f
                            },
                            onDrag = { change, drag -> change.consume(); trimLeftPx += drag.x },
                        )
                    },
            )

            // Right trim handle.
            Box(
                Modifier
                    .offset { IntOffset((left + width).roundToInt(), rowTop.roundToInt()) }
                    .size(with(density) { HandleW }, with(density) { rowH.toDp() })
                    .clip(RoundedCornerShape(4.dp))
                    .background(StudioColors.Accent)
                    .pointerInput(sel.id, pps) {
                        detectDragGestures(
                            onDragEnd = {
                                commitRightTrim(sel, trimRightPx, pxPerUs, onIntent)
                                trimRightPx = 0f
                            },
                            onDrag = { change, drag -> change.consume(); trimRightPx += drag.x },
                        )
                    },
            )
        }
    }
}

// --- gesture commit helpers ------------------------------------------------

private fun commitLeftTrim(clip: EditClip, dxPx: Float, pxPerUs: Float, onIntent: (EditorIntent) -> Unit) {
    val dxTimelineUs = (dxPx / pxPerUs).toLong()
    if (clip.isStill) {
        // Drag left edge = move the still's start.
        onIntent(EditorIntent.MoveSelected((clip.timelineStartUs + dxTimelineUs).coerceAtLeast(0L)))
    } else {
        val newIn = clip.sourceInUs + (dxTimelineUs * clip.speed).toLong()
        onIntent(EditorIntent.TrimSelected(newIn.coerceAtLeast(0L), clip.effectiveSourceOutUs))
    }
}

private fun commitRightTrim(clip: EditClip, dxPx: Float, pxPerUs: Float, onIntent: (EditorIntent) -> Unit) {
    val dxTimelineUs = (dxPx / pxPerUs).toLong()
    if (clip.isStill) {
        val newDur = (clip.stillDurationUs + dxTimelineUs).coerceAtLeast(100_000L)
        onIntent(EditorIntent.TrimSelected(0L, newDur))
    } else {
        val newOut = clip.effectiveSourceOutUs + (dxTimelineUs * clip.speed).toLong()
        onIntent(EditorIntent.TrimSelected(clip.sourceInUs, newOut.coerceAtLeast(clip.sourceInUs + 100_000L)))
    }
}

/** Where a long-press cross-lane drag (ADR-0005) lands: an existing text lane,
 *  a brand-new lane (dropped below all lanes), or neither ([trackId] null +
 *  [newLane] false → keep the source lane, a plain horizontal move). */
private data class DropTarget(val trackId: String?, val newLane: Boolean)

private fun resolveDrop(
    y: Float,
    textTop: Float,
    textRowPx: Float,
    overlayLanes: List<EditTrack>,
    draggedIsText: Boolean,
): DropTarget {
    overlayLanes.forEachIndexed { i, tt ->
        val top = textTop + i * (textRowPx + LANE_GAP_PX)
        // Include the gap above each lane in its band so the boundary between
        // lanes is never a dead zone the finger can fall into.
        if (y in (top - LANE_GAP_PX)..(top + textRowPx)) {
            // 互不混拖 (ADR-0006): a media clip only lands on an Overlay lane, a
            // text clip only on a Text lane. A wrong-kind lane → keep source lane.
            val sameFamily = (tt.kind == TrackKind.Text) == draggedIsText
            return if (sameFamily) DropTarget(tt.id, false) else DropTarget(null, false)
        }
    }
    // Below the last lane → a NEW lane of the dragged clip's family, until that
    // family hits its own cap; above the region → same lane.
    val lastBottom = textTop + overlayLanes.size * (textRowPx + LANE_GAP_PX)
    val sameFamilyCount = overlayLanes.count { (it.kind == TrackKind.Text) == draggedIsText }
    val cap = if (draggedIsText) MAX_TEXT_LANES else MAX_OVERLAY_LANES
    return if (y > lastBottom && sameFamilyCount < cap) DropTarget(null, true)
    else DropTarget(null, false)
}

private fun hitTest(
    tracks: List<EditTrack>,
    atUs: Long,
    y: Float,
    videoTop: Float,
    videoPx: Float,
    textTop: Float,
    textRowPx: Float,
    overlayLanes: List<EditTrack>,
): EditClip? {
    if (y in videoTop..(videoTop + videoPx)) {
        return tracks.firstOrNull { it.kind == TrackKind.Video }
            ?.clips?.firstOrNull { atUs in it.timelineStartUs until it.timelineEndUs }
    }
    overlayLanes.forEachIndexed { i, tt ->
        val top = textTop + i * (textRowPx + LANE_GAP_PX)
        if (y in top..(top + textRowPx)) {
            return tt.clips.firstOrNull { atUs in it.timelineStartUs until it.timelineEndUs }
        }
    }
    return null
}

private fun rowOf(
    clip: EditClip,
    track: EditTrack?,
    videoTop: Float,
    videoPx: Float,
    textTop: Float,
    textRowPx: Float,
    overlayLanes: List<EditTrack>,
): Pair<Float, Float> {
    if (track == null || track.kind == TrackKind.Video) return videoTop to videoPx
    val idx = overlayLanes.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
    return (textTop + idx * (textRowPx + LANE_GAP_PX)) to textRowPx
}

// --- drawing ---------------------------------------------------------------

private fun drawRuler(scope: DrawScope, centerX: Float, playheadUs: Long, pxPerUs: Float, rulerPx: Float, density: Density) = with(scope) {
    drawRect(StudioColors.Surface, topLeft = Offset(0f, 0f), size = Size(size.width, rulerPx))
    // Choose a "nice" tick interval so labels stay ~80px apart.
    val targetPx = 90f
    val rawUs = targetPx / pxPerUs
    val stepUs = niceStepUs(rawUs.toLong())
    val firstTickUs = ((playheadUs - (centerX / pxPerUs).toLong()) / stepUs) * stepUs
    val paint = Paint().apply {
        color = StudioColors.OnSurfaceMuted.toArgb()
        textSize = with(density) { 10.dp.toPx() }
        isAntiAlias = true
    }
    var t = firstTickUs
    while (true) {
        val x = centerX + (t - playheadUs) * pxPerUs
        if (x > size.width + 40f) break
        if (x >= -40f) {
            drawLine(StudioColors.OnSurfaceMuted, Offset(x, rulerPx - 8f), Offset(x, rulerPx), strokeWidth = 1.5f)
            drawContext.canvas.nativeCanvas.drawText(formatUs(t), x + 4f, rulerPx - 10f, paint)
        }
        t += stepUs
    }
}

private fun drawClipBlock(
    scope: DrawScope, clip: EditClip, leftX: Float, widthPx: Float,
    top: Float, heightPx: Float, selected: Boolean, thumbnails: ThumbnailProvider,
    engineOwnsThumbs: Boolean = false,
) = with(scope) {
    if (leftX + widthPx < 0f || leftX > size.width) return@with
    // When the engine renders the filmstrip for this band (main video track), it
    // owns every pixel over the clip and clears everything else transparent — so
    // we must NOT paint a placeholder tint/separators here: at the clip edges and
    // in not-yet-filled cells it would leak out past the engine's thumbnails as a
    // mismatched band. Only the selection border stays host-drawn.
    if (!engineOwnsThumbs) {
        val tint = placeholderTint(clip.id)
        drawRoundRectCompat(tint, leftX, top, widthPx, heightPx, 8f)
        // Placeholder filmstrip: faint vertical frame separators.
        val frameW = 40f
        var fx = leftX
        while (fx < leftX + widthPx) {
            drawLine(Color(0x22FFFFFF), Offset(fx, top), Offset(fx, top + heightPx), strokeWidth = 1f)
            fx += frameW
        }
    }
    if (clip.speed != 1f) {
        drawRoundRectCompat(Color(0xCC000000), leftX + 6f, top + heightPx - 22f, 52f, 16f, 4f)
    }
    if (selected) drawSelection(scope, leftX, top, widthPx, heightPx)
}

private fun drawTextClipBlock(
    scope: DrawScope, clip: EditClip, leftX: Float, widthPx: Float,
    top: Float, heightPx: Float, selected: Boolean,
) = with(scope) {
    if (leftX + widthPx < 0f || leftX > size.width) return@with
    drawRoundRectCompat(StudioColors.TrackText, leftX, top, widthPx, heightPx, 6f)
    if (selected) drawSelection(scope, leftX, top, widthPx, heightPx)
}

private fun drawKeyframeDiamond(scope: DrawScope, cx: Float, cy: Float, filled: Boolean) = with(scope) {
    if (cx < -16f || cx > size.width + 16f) return@with
    val r = 7f
    val path = androidx.compose.ui.graphics.Path().apply {
        moveTo(cx, cy - r); lineTo(cx + r, cy); lineTo(cx, cy + r); lineTo(cx - r, cy); close()
    }
    // White core so it reads on any clip tint; accent ring when it sits on the
    // playhead (the one the ◆ button would delete).
    drawPath(path, Color.White)
    if (filled) {
        drawPath(path, StudioColors.Accent, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f))
    } else {
        drawPath(path, Color(0xCC000000), style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5f))
    }
}

private fun drawSelection(scope: DrawScope, leftX: Float, top: Float, widthPx: Float, heightPx: Float) = with(scope) {
    drawRoundRectCompat(StudioColors.SelectionBorder, leftX, top, widthPx, heightPx, 8f, fill = false, stroke = 3f)
}

private fun DrawScope.drawRoundRectCompat(
    color: Color, left: Float, top: Float, width: Float, height: Float, radius: Float,
    fill: Boolean = true, stroke: Float = 0f,
) {
    val cr = androidx.compose.ui.geometry.CornerRadius(radius, radius)
    if (fill) {
        drawRoundRect(color, Offset(left, top), Size(width, height), cr)
    } else {
        drawRoundRect(
            color, Offset(left, top), Size(width, height), cr,
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke),
        )
    }
}

// --- formatting ------------------------------------------------------------

private fun niceStepUs(raw: Long): Long {
    val steps = listOf(
        100_000L, 200_000L, 500_000L, 1_000_000L, 2_000_000L, 5_000_000L,
        10_000_000L, 30_000_000L, 60_000_000L, 120_000_000L, 300_000_000L,
    )
    return steps.firstOrNull { it >= raw } ?: steps.last()
}

private fun formatUs(us: Long): String {
    val totalSec = us / 1_000_000
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

/**
 * The engine's Filmstrip Surface (ADR-0044) — a [android.view.SurfaceView] handed
 * to the native FilmstripRenderer, which owns a second GL output window in the
 * shared-EGL group and tiles Filmstrip Cache thumbnails into it.
 *
 * setZOrderOnTop(true): the surface composites ABOVE the Compose window (the
 * timeline Canvas), so engine-drawn pixels are visible over the clip band. Touch
 * is unaffected — this view is non-clickable/non-focusable and the gesture Canvas
 * sits after it in the Box, so Compose hit-testing still routes all pointer input
 * to the Canvas. The surface lifecycle mirrors the preview SurfaceView: attach on
 * created/changed, detach (null) on destroyed; the renderer swaps its EGL window
 * on its own render thread.
 */
@Composable
private fun FilmstripSurface(
    onIntent: (EditorIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cb = rememberUpdatedState(onIntent)
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            android.view.SurfaceView(ctx).apply {
                setZOrderOnTop(true)
                // TRANSLUCENT so the engine can blend thumbnails over the Compose
                // timeline: outside a clip (before start / after end) and in unfilled
                // gaps the surface stays transparent instead of showing an opaque
                // full-width band that overhangs the actual clip on both sides.
                holder.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
                isClickable = false
                isFocusable = false
                holder.addCallback(object : android.view.SurfaceHolder.Callback {
                    override fun surfaceCreated(h: android.view.SurfaceHolder) {
                        cb.value(EditorIntent.SetFilmstripSurface(h.surface))
                    }
                    override fun surfaceChanged(
                        h: android.view.SurfaceHolder, format: Int, width: Int, height: Int,
                    ) {
                        cb.value(EditorIntent.SetFilmstripSurface(h.surface))
                    }
                    override fun surfaceDestroyed(h: android.view.SurfaceHolder) {
                        cb.value(EditorIntent.SetFilmstripSurface(null))
                    }
                })
            }
        },
    )
}
