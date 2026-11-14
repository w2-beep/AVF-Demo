package com.example.audio_video_framework_demo.studio.ui

import android.graphics.Paint
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.audio_video_framework_demo.shared.AvfLog
import com.example.audio_video_framework_demo.studio.EditorIntent
import com.example.audio_video_framework_demo.studio.StudioUiState
import com.example.audio_video_framework_demo.studio.model.ClipTrimMath
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.EditTrack
import com.example.audio_video_framework_demo.studio.model.TrackKind
import com.example.audio_video_framework_demo.studio.model.EffectCatalog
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

// Effect Segment block colour (特效轨, 剪映 画面特效): a purple that reads apart from
// clip/text blocks so the Effect Lane is visually its own lane.
private val EFFECT_BLOCK_COLOR = Color(0xFF6D45D9)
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
// 特效轨 cap (剪映 画面特效, demo ADR-0009): max stacked Effect Lanes.
private const val MAX_EFFECT_LANES = com.example.audio_video_framework_demo.studio.model.EditProject.MAX_EFFECT_LANES
// Filmstrip Surface width as a multiple of the viewport. The engine pre-renders
// this much band CENTRED on the anchor; the host scrolls it (into both margins)
// with a Compose translation keyed on the live playhead — so seek/playback move
// the strip in the SAME frame + source as the ruler (no jitter), and re-tiling is
// only needed when the playhead nears the pre-rendered edge (ADR-0044 / ADR-0007).
private const val FILM_SPAN = 3f

// Tag for the double-buffer anchor state-machine logs (ADR-0044 / ADR-0007), routed
// to the unified device log via AvfLog so re-anchor/swap events sit next to the
// engine's "filmstrip anchor[k]" / "filmstrip presented[k]" lines.
private const val FILM_TAG = "avf.Filmstrip2B"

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
    filmPresented: kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow(),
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
    // Effect Segment trim accumulators (特效段, 剪映 画面特效). Separate from the clip
    // ones above (selection is mutually exclusive, but keeping them distinct avoids
    // any cross-talk). The frame follows the finger live in Compose; the geometry
    // commits on release as ONE undoable TrimSelectedEffect (demo ADR-0009).
    var fxTrimLeftPx by remember { mutableStateOf(0f) }
    var fxTrimRightPx by remember { mutableStateOf(0f) }
    // Effect Segment body-move accumulators (拖动移动整段). fxMovePx = along the lane
    // (X), fxMoveY = across lanes (Y, 长按跨轨). Folded into the segment's live
    // left/top so frame + fill + handles shift together; commit ONE
    // MoveSelectedEffect (start + lane) on release.
    var fxMovePx by remember { mutableStateOf(0f) }
    var fxMoveY by remember { mutableStateOf(0f) }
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
    // Effect Lanes (特效轨, 剪映 画面特效): one row PER occupied lane, packed DIRECTLY
    // below the overlay lanes — no permanent "new overlay lane" gap between them
    // (that reserve is only meaningful mid-overlay-drag). One extra "drop = new lane"
    // row while below the cap so a cross-lane effect drag has somewhere to land.
    val effectRows = state.project.effectLaneCount
    val effectDropSlot = if (effectRows in 1 until MAX_EFFECT_LANES) 1 else 0
    // Total scroll height = whichever band reaches lower: overlay lanes + their
    // new-lane drop reserve, OR overlay lanes + effect lanes + effect drop reserve.
    val overlayBottomRows = nLanes + newLaneSlots
    val effectBottomRows = if (effectRows > 0) nLanes + effectRows + effectDropSlot else 0
    val contentH = with(density) { LaneGap.toPx() } +
        maxOf(overlayBottomRows, effectBottomRows) * laneStepPx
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

        // --- Filmstrip DOUBLE-BUFFER anchor (ADR-0044 / host ADR-0007) ------------
        // The strip's on-screen scroll is a HOST Compose translation keyed on the
        // LIVE playhead (thumbnails + ruler derive X from the SAME playheadUs in the
        // SAME frame → no jitter). The engine tiles a band FILM_SPAN× the viewport
        // ONCE per low-frequency ANCHOR; the host slides it with translationX.
        //
        // To make a re-anchor FLASH-FREE we keep TWO engine surfaces (two anchors):
        //   • displayedAnchor — the band on-screen; drives the visible layer.
        //   • pendingAnchor    — the next anchor pre-rendered into the SPARE layer.
        // We prepare the spare early; when the engine reports it presented
        // (state.filmPresentedAnchorUs) we flip visibility + translation of both
        // layers in ONE recomposition — the visible pixels are identical across the
        // swap (same clip/cache, same playhead), so there is no flash.
        // anchor = (anchorUs, anchorPps): pps it was tiled at (a zoom → scaleX).
        var displayedAnchor by remember { mutableStateOf<Pair<Long, Float>?>(null) }
        var pendingAnchor by remember { mutableStateOf<Pair<Long, Float>?>(null) }
        var visibleIndex by remember { mutableStateOf(0) }

        // Band half-coverage (playhead-relative) is (FILM_SPAN/2 − 0.5)×widthPx = w.
        val prepareThresholdPx = widthPx * 0.45f                       // start prepare
        val hardEdgePx = widthPx * ((FILM_SPAN - 1f) / 2f - 0.1f)      // ~0.9w force-swap
        val jumpPx = widthPx * ((FILM_SPAN - 1f) / 2f)                 // ~1.0w hard re-anchor
        if (widthPx > 0f && pxPerUs > 0f) {
            LaunchedEffect(playheadUs, pps, widthPx) {
                val disp = displayedAnchor
                if (disp == null) {                       // first anchor → visible[0]
                    visibleIndex = 0
                    displayedAnchor = playheadUs to pps
                    AvfLog.info(FILM_TAG, "init anchor[0]=${playheadUs / 1000}ms pps=$pps")
                    onIntent(EditorIntent.SetFilmstripAnchor(0, playheadUs))
                    return@LaunchedEffect
                }
                val driftPx = kotlin.math.abs((playheadUs - disp.first) * pxPerUs)
                val spare = 1 - visibleIndex
                when {
                    driftPx > jumpPx -> {
                        // Big jump (tap ruler / seek): viewport already off the band —
                        // no seamless swap possible, hard re-anchor the VISIBLE surface.
                        AvfLog.info(FILM_TAG, "JUMP hard-reanchor vis[$visibleIndex]=" +
                            "${playheadUs / 1000}ms drift=${driftPx.toInt()}px")
                        pendingAnchor = null
                        displayedAnchor = playheadUs to pps
                        onIntent(EditorIntent.SetFilmstripAnchor(visibleIndex, playheadUs))
                    }
                    driftPx > prepareThresholdPx -> {
                        // Continuous drift: pre-render the next anchor into the SPARE
                        // ONCE per cycle (held until the swap — NOT re-chased every
                        // frame, which would thrash the spare during playback); the
                        // swap happens on the presented callback below.
                        if (pendingAnchor == null) {
                            pendingAnchor = playheadUs to pps
                            AvfLog.info(FILM_TAG, "prepare spare[$spare]=" +
                                "${playheadUs / 1000}ms drift=${driftPx.toInt()}px")
                            onIntent(EditorIntent.SetFilmstripAnchor(spare, playheadUs))
                        }
                        // Fallback: if the spare hasn't presented by ~0.9w, swap anyway
                        // (a momentary partial band beats scrolling into blank).
                        if (driftPx > hardEdgePx) {
                            AvfLog.info(FILM_TAG, "HARD-EDGE force-swap -> vis[$spare] " +
                                "drift=${driftPx.toInt()}px (spare not presented yet)")
                            displayedAnchor = pendingAnchor ?: (playheadUs to pps)
                            pendingAnchor = null
                            visibleIndex = spare
                        }
                    }
                }
                // Zoom settle: the tiling is scale-specific, so re-tile at the new
                // pps. Debounced by this effect restarting on every pinch step (each
                // cancels the delay) → fires ~150ms after the LAST zoom; scaleX gives
                // the live stretch meanwhile (对齐剪映). Skipped if a branch above
                // already re-anchored to the current pps.
                if (displayedAnchor?.second != pps) {
                    kotlinx.coroutines.delay(150L)
                    AvfLog.info(FILM_TAG, "zoom-settle re-tile vis[$visibleIndex]=" +
                        "${playheadUs / 1000}ms pps=$pps")
                    displayedAnchor = playheadUs to pps
                    onIntent(EditorIntent.SetFilmstripAnchor(visibleIndex, playheadUs))
                }
            }

            // Flash-free swap: collect the engine's Anchor-Presented EVENTS (a
            // SharedFlow, NOT a coalescing state field — two renderers can present
            // in one frame and a single state value would drop the swap trigger,
            // wedging pendingAnchor). When the SPARE's pending anchor presents, flip
            // visibility + translation of both layers in ONE recomposition (atomic).
            // Keyed on Unit so the collector spans recompositions; pendingAnchor /
            // visibleIndex are read live from their MutableState on each event.
            LaunchedEffect(Unit) {
                filmPresented.collect { anchorUs ->
                    val pend = pendingAnchor ?: return@collect
                    if (anchorUs == pend.first) {
                        val to = 1 - visibleIndex
                        AvfLog.info(FILM_TAG, "SWAP presented=${anchorUs / 1000}ms" +
                            " -> vis[$to] (flash-free)")
                        displayedAnchor = pend
                        pendingAnchor = null
                        visibleIndex = to
                    }
                }
            }

            // Fill coverage = UNION of both bands (displayed ∪ pending) so the spare's
            // leading margin is decoded before the swap and the displayed band is not
            // evicted out from under itself. Debounced (120ms) to coalesce bursts.
            LaunchedEffect(displayedAnchor, pendingAnchor, pps, widthPx) {
                val d = displayedAnchor ?: return@LaunchedEffect
                kotlinx.coroutines.delay(120L)
                val halfSpanUs = ((FILM_SPAN / 2f) * widthPx / pxPerUs).toLong()
                val centers = listOfNotNull(d.first, pendingAnchor?.first)
                val loUs = (centers.min() - halfSpanUs).coerceAtLeast(0L)
                val hiUs = centers.max() + halfSpanUs
                onIntent(EditorIntent.SetFilmstripView(loUs, hiUs, pps))
            }
        }

        // Overlay Filmstrip Band lane layout (ADR-0044 addendum). Push each 画中画
        // (Overlay-kind) lane's row rect into the SURFACE-LOCAL frame: y is the lane
        // top measured from the overlay surface's top (which the host pins under the
        // video band and scrolls with translationY), so it is scroll-INDEPENDENT and
        // only changes when the lane set/order does. Text lanes are skipped (no
        // decodable source). Re-pushed when the overlay lane list changes.
        val laneGapPx = with(density) { LaneGap.toPx() }
        LaunchedEffect(overlayLanes, laneStepPx, textRowPx, laneGapPx) {
            val ids = ArrayList<String>()
            val ys = ArrayList<Float>()
            val hs = ArrayList<Float>()
            overlayLanes.forEachIndexed { i, tt ->
                if (tt.kind == TrackKind.Overlay) {
                    ids.add(tt.id)
                    ys.add(laneGapPx + i * laneStepPx)
                    hs.add(textRowPx)
                }
            }
            onIntent(EditorIntent.SetFilmstripOverlayLayout(ids, ys, hs))
        }

        fun usToX(us: Long) = centerX + (us - playheadUs) * pxPerUs

        // Per-layer transform. Each surface maps time t to screen-x
        //   centreX + scaleX·(t−anchor)·anchorPps + translationX
        // With scaleX = pps/anchorPps and translationX = (anchor−playhead)·pxPerUs
        // (CURRENT pps), this collapses to usToX(t) — frame-locked to the ruler at
        // any zoom (scaleX absorbs a mid-pinch zoom until the settle re-tile).
        fun transformFor(a: Pair<Long, Float>?): Pair<Float, Float> {
            if (a == null) return 0f to 1f
            val tx = (a.first - playheadUs) * pxPerUs
            val sx = if (a.second > 0f) pps / a.second else 1f
            return tx to sx
        }
        val (dispTx, dispSx) = transformFor(displayedAnchor)
        val (pendTx, pendSx) = transformFor(pendingAnchor)
        // Captured here (BoxWithConstraints scope) so the nested Box's BoxScope can
        // use it — maxWidth isn't reachable as an implicit receiver inside the Box.
        val filmSurfaceWidth = maxWidth * FILM_SPAN.toInt()

        // Two Filmstrip Surfaces (ADR-0044 double-buffer), both engine GL outputs over
        // the main-video band, using AndroidEmbeddedExternalSurface (TextureView-level,
        // IN-APP composited) so thumbnails + Compose overlay present atomically. The
        // visible one is alpha=1 with the displayed transform; the spare is alpha=0
        // (still rendered → pre-warmed) with the pending transform. On a swap both
        // flip in the same recomposition, so the visible pixels never jump.
        Box(
            modifier = Modifier
                .offset { IntOffset(0, videoTop.roundToInt()) }
                .fillMaxWidth()
                .height(VideoH)
                .clipToBounds(),
            contentAlignment = Alignment.Center,
        ) {
            for (target in 0..1) {
                val shown = target == visibleIndex
                val tx = if (shown) dispTx else pendTx
                val sx = if (shown) dispSx else pendSx
                FilmstripSurface(
                    target = target,
                    onIntent = onIntent,
                    modifier = Modifier
                        .requiredWidth(filmSurfaceWidth)
                        .fillMaxHeight()
                        .graphicsLayer {
                            translationX = tx
                            scaleX = sx
                            alpha = if (shown) 1f else 0f
                        },
                )
            }
        }

        // Overlay Filmstrip Band (ADR-0044 addendum): ONE double-buffered surface pair
        // (targets 2/3) covering the WHOLE 画中画 region — the engine tiles every
        // overlay lane into its own row (film_overlay_layout), so the surface count
        // stays 4 regardless of lane count. It SHARES the Main band's horizontal
        // (time) transform (dispTx/dispSx — zoom/scroll stay lockstep) but scrolls
        // vertically on its own via translationY = -scrollY (the main track is
        // pinned; overlay lanes scroll). Clipped to the scroll viewport so it never
        // paints over the video band, and declared BEFORE the Canvas so the ruler /
        // clip labels / selection composite on top.
        val overlaySurfaceH = (LaneGap + laneStep * (nLanes + newLaneSlots))
            .coerceAtLeast(timelineH - RulerH - VideoH)
        Box(
            modifier = Modifier
                .offset { IntOffset(0, scrollTopPx.roundToInt()) }
                .fillMaxWidth()
                .height(timelineH - RulerH - VideoH)
                .clipToBounds(),
            contentAlignment = Alignment.TopCenter,
        ) {
            for (target in 2..3) {
                val shown = (target - 2) == visibleIndex
                val tx = if (shown) dispTx else pendTx
                val sx = if (shown) dispSx else pendSx
                FilmstripSurface(
                    target = target,
                    onIntent = onIntent,
                    modifier = Modifier
                        .requiredWidth(filmSurfaceWidth)
                        .height(overlaySurfaceH)
                        .graphicsLayer {
                            translationX = tx
                            translationY = -scrollY
                            scaleX = sx
                            alpha = if (shown) 1f else 0f
                        },
                )
            }
        }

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
                            // A tap near a main-track internal boundary selects that
                            // Transition Boundary (剪映 转场) rather than a clip.
                            val boundaryHit = run {
                                val vt = state.project.mainVideoTrack ?: return@run null
                                if (pos.y !in videoTop..(videoTop + videoPx)) return@run null
                                val cs = vt.sortedClips
                                var best: String? = null
                                // Match the enlarged chip half-width so taps anywhere on
                                // the visible 转场 button register (nearest boundary wins).
                                var bestDx = 26f
                                for (i in 0 until cs.size - 1) {
                                    val bx = centerX + (cs[i].timelineEndUs - playheadState.value) * pxPerUs0
                                    val d = kotlin.math.abs(pos.x - bx)
                                    if (d <= bestDx) { bestDx = d; best = cs[i].id }
                                }
                                best
                            }
                            // A tap on an Effect Lane row selects the Effect Segment on
                            // THAT lane under the finger (特效段, 剪映 画面特效, 多轨).
                            val effectHit = run {
                                if (state.project.effectSegments.isEmpty()) return@run null
                                val step = textRowPx + LANE_GAP_PX
                                val effBase = tTop + overlayLanes.size * step
                                val lane = ((pos.y - effBase) / step).toInt()
                                if (lane < 0 || lane >= state.project.effectLaneCount) return@run null
                                val rowTop = effBase + lane * step
                                if (pos.y !in rowTop..(rowTop + textRowPx)) return@run null
                                state.project.effectSegmentsOnLane(lane)
                                    .lastOrNull { tappedUs >= it.startUs && tappedUs < it.endUs }?.id
                            }
                            if (kfHit != null) {
                                onIntent(EditorIntent.Seek(kfHit, interactive = false))
                            } else if (boundaryHit != null) {
                                onIntent(EditorIntent.SelectBoundary(boundaryHit))
                            } else if (effectHit != null) {
                                onIntent(EditorIntent.SelectEffect(effectHit))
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
                    drawClipBlock(this, clip, usToX(clip.timelineStartUs) + dx, clip.timelineDurationUs * pxPerUs, videoTop, videoPx, state.selectedClipId == clip.id, thumbnails, engineOwnsThumbs = true, reversing = state.reversingClipId == clip.id)
                }
            }
            if (selTrackKind == TrackKind.Video) {
                state.selectedClip?.let { drawSelKeyframes(it, videoTop, videoPx) }
            }

            // Transition Boundary chips (剪映 转场): one per internal main-track
            // boundary — filled when a Transition sits there, an outline "+" when
            // empty, accent ring when selected. Hidden mid-drag (boundaries move).
            if (dragging == null) {
                state.project.mainVideoTrack?.let { vt ->
                    val cs = vt.sortedClips
                    val cy = videoTop + videoPx / 2f
                    // Chip sized to the filmstrip band (剪映 转场按钮 ~ 半个胶片带高),
                    // clamped so it stays tappable on short bands and not huge on tall.
                    val chipR = (videoPx * 0.26f).coerceIn(20f, 34f)
                    for (i in 0 until cs.size - 1) {
                        val bx = usToX(cs[i].timelineEndUs)
                        if (bx < -20f || bx > size.width + 20f) continue
                        drawTransitionChip(
                            this, bx, cy, chipR,
                            active = vt.transitionAfter(cs[i].id) != null,
                            selected = state.selectedBoundaryId == cs[i].id,
                        )
                    }
                }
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
                            // 画中画: the Overlay Filmstrip Band surface draws the
                            // thumbnails (engineOwnsThumbs → no placeholder tint), so
                            // the engine pixels show through the transparent Canvas —
                            // EXCEPT the lifted clip, which is drawn as a tint block so
                            // it stays visible following the finger during a move.
                            drawClipBlock(this, clip, leftX, w, drawTop, textRowPx, state.selectedClipId == clip.id, thumbnails, engineOwnsThumbs = !isDragging, reversing = state.reversingClipId == clip.id)
                        }
                    }
                }
                if (selTrackKind != null && selTrackKind != TrackKind.Video) {
                    state.selectedClip?.let { sel ->
                        val (rowTop, rowH) = rowOf(sel, state.project.trackOf(sel.id), videoTop, videoPx, textTopScreen, textRowPx, overlayLanes)
                        drawSelKeyframes(sel, rowTop, rowH)
                    }
                }
                // Effect Lane (特效轨, 剪映 画面特效): each Effect Segment as a labelled
                // block below the overlay lanes. The selected segment's block follows
                // the trim handles LIVE (reads fxTrim*Px, same geometry as the white
                // frame) so the purple fill stretches WITH the finger — never lagging
                // behind the frame until release (latency-and-hot-update: 实时跟手).
                if (state.project.effectSegments.isNotEmpty()) {
                    val step = textRowPx + LANE_GAP_PX
                    val effBase = textTopScreen + overlayLanes.size * step
                    val fxMinWpx = com.example.audio_video_framework_demo.studio.model
                        .ProjectEdit.EFFECT_MIN_US * pxPerUs
                    for (seg in state.project.effectSegments) {
                        val live = seg.id == state.selectedEffectId
                        val lx = usToX(seg.startUs) +
                            if (live) fxTrimLeftPx + fxMovePx else 0f
                        val w = (seg.durationUs * pxPerUs +
                            if (live) fxTrimRightPx - fxTrimLeftPx else 0f)
                            .coerceAtLeast(fxMinWpx)
                        // Selected segment follows the finger vertically too (fxMoveY)
                        // so its fill rides with the cross-lane drag (实时跟手).
                        val top = effBase + seg.laneIndex * step + if (live) fxMoveY else 0f
                        drawEffectSegmentBlock(
                            this, EffectCatalog.label(seg.effectName),
                            lx, w, top, textRowPx, density,
                        )
                    }
                }
            }

            // Selection border - drawn on the Canvas (not a Compose Box) so it
            // extends freely past the parent's maxWidth when clip > screen.
            val selBorder = state.selectedClip
            if (selBorder != null && dragging == null) {
                val selTrack = state.project.trackOf(selBorder.id)
                val (sTop, sH) = rowOf(selBorder, selTrack, videoTop, videoPx, textTopScreen, textRowPx, overlayLanes)
                val underVideo = selTrack?.kind?.isOverlayLane == true && sTop < scrollTopPx
                if (!underVideo) {
                    val hW = with(density) { HandleW.toPx() }
                    val seal = with(density) { 2.dp.toPx() }
                    val bLeft = usToX(selBorder.timelineStartUs) + trimLeftPx
                    val bW = (selBorder.timelineDurationUs * pxPerUs + trimRightPx - trimLeftPx)
                        .coerceAtLeast(hW)
                    val fLeft = bLeft - hW + seal
                    val fW = bW + 2f * (hW - seal)
                    val cR = with(density) { 2.dp.toPx() }
                    val sW = with(density) { 2.dp.toPx() }
                    drawRoundRectCompat(StudioColors.SelectionBorder, fLeft, sTop, fW, sH, cR, fill = false, stroke = sW)
                }
            }

            // Effect segment selection border.
            state.selectedEffect?.let { selFx ->
                val hW = with(density) { HandleW.toPx() }
                val seal = with(density) { 2.dp.toPx() }
                val fxStep = textRowPx + LANE_GAP_PX
                val fxBase = textTopScreen + overlayLanes.size * fxStep
                val effTop = fxBase + selFx.laneIndex * fxStep + fxMoveY
                val fxMinW = com.example.audio_video_framework_demo.studio.model
                    .ProjectEdit.EFFECT_MIN_US * pxPerUs
                val bLeft = usToX(selFx.startUs) + fxTrimLeftPx + fxMovePx
                val bW = (selFx.durationUs * pxPerUs + fxTrimRightPx - fxTrimLeftPx)
                    .coerceAtLeast(fxMinW)
                val fLeft = bLeft - hW + seal
                val fW = bW + 2f * (hW - seal)
                val cR = with(density) { 2.dp.toPx() }
                val sW = with(density) { 2.dp.toPx() }
                drawRoundRectCompat(StudioColors.SelectionBorder, fLeft, effTop, fW, textRowPx, cR, fill = false, stroke = sW)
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
        // An overlay-lane clip scrolled UP under the pinned video band must NOT paint
        // its (unclipped) white frame over the video — hide it once its row top slides
        // above the scroll viewport. The main Video clip is pinned (row = videoTop),
        // so it's exempt.
        val selRowTop = sel?.let {
            rowOf(it, state.project.trackOf(it.id), videoTop, videoPx, textTopScreen, textRowPx, overlayLanes).first
        }
        val selUnderVideo = sel != null &&
            state.project.trackOf(sel.id)?.kind?.isOverlayLane == true &&
            (selRowTop ?: 0f) < scrollTopPx
        if (sel != null && draggingId == null && !selUnderVideo) {
            val track = state.project.trackOf(sel.id)
            val (rowTop, rowH) = rowOf(sel, track, videoTop, videoPx, textTopScreen, textRowPx, overlayLanes)
            val baseLeft = usToX(sel.timelineStartUs)
            val baseW = sel.timelineDurationUs * pxPerUs
            val handleWpx = with(density) { HandleW.toPx() }
            // Height matches the thumbnail band exactly (no vertical overshoot).
            val selTop = rowTop
            val selHdp = with(density) { rowH.toDp() }

            // Trim range clamps (剪映: a handle stops at the material's edge). A video
            // clip cannot extend past its SOURCE — pulling `out` beyond sourceDuration
            // (or `in` below 0) only tiles the last cached frame → junk thumbnails
            // "冒出来". Stills (image/text/freeze) have no source → free to stretch,
            // capped only by the timeline origin and a minimum duration. All ranges are
            // in TIMELINE px (the space trimLeftPx/trimRightPx accumulate in). The math
            // lives in ClipTrimMath so the frame, both handles AND the live preview all
            // read ONE derivation and stop together at the edge.
            val trimClamps = ClipTrimMath.clamps(sel, pxPerUs)
            val leftExtendPx = trimClamps.leftExtendPx
            val rightExtendPx = trimClamps.rightExtendPx
            val maxShrinkPx = trimClamps.maxShrinkPx

            // Gesture-restart key for the trim handles. The onDrag/onDragEnd closures
            // capture `sel` + the clamps above; Compose only re-runs a pointerInput
            // (re-binding those captures) when a key changes. Keying on sel.id + pps
            // alone left the closures pinned to the FIRST selection snapshot, so after
            // a commit every later drag re-based off the ORIGINAL (untrimmed) source —
            // the clip sprang back toward full length on release ("弹回") and the strip
            // tiled past the handle to the old source end ("冒"). Include every field
            // the captures derive from so the closures refresh after each commit. Safe:
            // a trim drag only pushes a native preview (never mutates sel) mid-gesture,
            // so this key is stable during a drag and re-keys only BETWEEN drags.
            val trimGestureKey = arrayOf<Any?>(
                sel.id, pps, sel.sourceInUs, sel.sourceOutUs, sel.sourceDurationUs,
                sel.timelineStartUs, sel.stillDurationUs, sel.speed,
            )

            // 剪映-style selection: ONE live frame. The white border AND both handles
            // are positioned from the SAME live geometry (base + trim offsets), so
            // dragging a handle extends the whole frame with it (the 伸缩 animation)
            // instead of nudging a detached handle while a static Canvas border stays
            // put. `dragOffsetPx` is 0 here (handles are hidden during a move drag).
            val left = baseLeft + dragOffsetPx + trimLeftPx        // thumbnail (clip) left
            val width = (baseW + trimRightPx - trimLeftPx).coerceAtLeast(handleWpx)

            // Handles flank the thumbnails on the OUTSIDE, so the FULL strip stays
            // exposed (exposed length ≈ thumbnail length, not clip − 2 handles). Each
            // bar overlaps a couple px INWARD (sealPx) to cover the tiny transparent
            // gap the engine leaves at a clip edge (kClipSeamHalfPx inset) — otherwise
            // a dark seam shows between the strip and the white bar.
            val sealPx = with(density) { 2.dp.toPx() }
            val selLeft = left - handleWpx + sealPx                // = left handle's outer edge
            val selWidth = width + 2f * (handleWpx - sealPx)       // spans both outer handle edges

            // Keep the corner radius SMALL: a big radius eats the straight part of the
            // handle bar, so the clip's top/bottom corners poke out past the rounding
            // and the frame no longer wraps the whole thumbnail (剪映 uses a subtle
            // radius). ~2dp gives a crisp near-square frame that fully covers the edge.
            val cornerR = 2.dp
            // Left/right handle bars round only their OUTER corners.
            val leftHandleShape = RoundedCornerShape(topStart = cornerR, bottomStart = cornerR)
            val rightHandleShape = RoundedCornerShape(topEnd = cornerR, bottomEnd = cornerR)

            // White frame border is drawn on the Canvas (not a Compose Box) so it
            // is NOT constrained by the parent's maxWidth when the clip is wider
            // than the screen.

            // Left trim handle — OUTSIDE the strip's left edge, overlapping sealPx in.
            Box(
                Modifier
                    .offset { IntOffset(selLeft.roundToInt(), selTop.roundToInt()) }
                    .size(HandleW, selHdp)
                    .clip(leftHandleShape)
                    .background(StudioColors.SelectionBorder)
                    .pointerInput(keys = trimGestureKey) {
                        detectDragGestures(
                            onDragEnd = {
                                commitLeftTrim(sel, trimLeftPx, pxPerUs, onIntent)
                                trimLeftPx = 0f
                            },
                            onDrag = { change, drag ->
                                change.consume()
                                // Clamp to source headroom (extend left) / min duration
                                // (shrink) so the handle can't pull in frames that don't
                                // exist ("冒出来"). Push EVERY frame (no throttle): the
                                // engine coalesces via film_seq_ (fill thread reads the
                                // LATEST snapshot), so per-frame pushes don't pile up.
                                trimLeftPx = (trimLeftPx + drag.x).coerceIn(-leftExtendPx, maxShrinkPx)
                                onIntent(filmTrimPreview(sel, trimLeftPx, pxPerUs, left = true))
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) { TrimGrip() }

            // Right trim handle — OUTSIDE the strip's right edge, overlapping sealPx in.
            Box(
                Modifier
                    .offset { IntOffset((left + width - sealPx).roundToInt(), selTop.roundToInt()) }
                    .size(HandleW, selHdp)
                    .clip(rightHandleShape)
                    .background(StudioColors.SelectionBorder)
                    .pointerInput(keys = trimGestureKey) {
                        detectDragGestures(
                            onDragEnd = {
                                commitRightTrim(sel, trimRightPx, pxPerUs, onIntent)
                                trimRightPx = 0f
                            },
                            onDrag = { change, drag ->
                                change.consume()
                                // Clamp to source headroom (extend right) / min duration
                                // (shrink) — see left handle. rightExtendPx = 0 for a clip
                                // already at its source end → the handle simply won't move
                                // outward, exactly like 剪映.
                                trimRightPx = (trimRightPx + drag.x).coerceIn(-maxShrinkPx, rightExtendPx)
                                onIntent(filmTrimPreview(sel, trimRightPx, pxPerUs, left = false))
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) { TrimGrip() }
        }

        // --- Selected Effect Segment overlay: selection frame + trim handles ---
        // 剪映: a selected 特效段 reads exactly like a selected clip — a white frame
        // with two grip handles on the Effect Lane row. An Effect Segment has no
        // source, so trim only respects a min duration + non-negative start; the
        // frame tracks the finger purely in Compose and commits ONE undoable
        // TrimSelectedEffect on release (demo ADR-0009). Selection is mutually
        // exclusive with a clip, so this and the clip overlay never coexist.
        val selFx = state.selectedEffect
        val fxRestTop = selFx?.let {
            textTopScreen + (overlayLanes.size + it.laneIndex) * (textRowPx + LANE_GAP_PX)
        }
        // Same rule as clips: don't paint the effect frame over the pinned video band
        // when its lane has scrolled up under it.
        val fxUnderVideo = selFx != null && (fxRestTop ?: 0f) < scrollTopPx
        if (selFx != null && draggingId == null && !fxUnderVideo) {
            val fxStep = textRowPx + LANE_GAP_PX
            val fxBase = textTopScreen + overlayLanes.size * fxStep
            // Fold the cross-lane drag (fxMoveY) into the row top so the frame,
            // body and handles all ride vertically with the finger (实时跟手).
            val effTop = fxBase + selFx.laneIndex * fxStep + fxMoveY
            val handleWpx = with(density) { HandleW.toPx() }
            val rowHdp = with(density) { textRowPx.toDp() }
            val minWpx = com.example.audio_video_framework_demo.studio.model
                .ProjectEdit.EFFECT_MIN_US * pxPerUs
            val baseLeft = usToX(selFx.startUs)
            val baseW = selFx.durationUs * pxPerUs
            val startPx = selFx.startUs * pxPerUs      // headroom to drag the left edge to 0

            // fxMovePx shifts the WHOLE segment (body-move); fxTrim*Px stretch one
            // edge. Only one gesture is live at a time, so folding move into `left`
            // moves frame + handles + fill together.
            val left = baseLeft + fxTrimLeftPx + fxMovePx
            val width = (baseW + fxTrimRightPx - fxTrimLeftPx).coerceAtLeast(minWpx)
            val sealPx = with(density) { 2.dp.toPx() }
            val selLeft = left - handleWpx + sealPx
            val selWidth = width + 2f * (handleWpx - sealPx)
            val cornerR = 2.dp
            val leftHandleShape = RoundedCornerShape(topStart = cornerR, bottomStart = cornerR)
            val rightHandleShape = RoundedCornerShape(topEnd = cornerR, bottomEnd = cornerR)
            val fxKey = arrayOf<Any?>(selFx.id, pps, selFx.startUs, selFx.durationUs, selFx.laneIndex)

            // Effect border is drawn on the Canvas (same reason as clip border).

            // Body-move: LONG-PRESS then drag the segment interior to reposition it
            // along the lane (X, 拖动整段) AND across lanes (Y, 长按跨轨移动) — unified
            // with clip move (haptic "pop" on lift, then follow the finger). A quick
            // drag isn't consumed → falls through to the Canvas arbiter as a scrub,
            // exactly like dragging over a clip. Composed BEFORE the handles so a grab
            // on an edge trims rather than moves. Frame + fill follow via
            // fxMovePx/fxMoveY; commit start + lane on release.
            val fxLaneCount = state.project.effectLaneCount
            Box(
                Modifier
                    .offset { IntOffset(left.roundToInt(), effTop.roundToInt()) }
                    .size(with(density) { width.toDp() }, rowHdp)
                    .pointerInput(keys = fxKey) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            },
                            onDragEnd = {
                                if (pxPerUs > 0f) {
                                    val toStart = selFx.startUs + (fxMovePx / pxPerUs).toLong()
                                    // Resolve the target lane from the frame's final top:
                                    // nearest row, allowing one new lane below the stack.
                                    val finalTop = fxBase + selFx.laneIndex * fxStep + fxMoveY
                                    val toLane = ((finalTop - fxBase) / fxStep)
                                        .roundToInt().coerceIn(0, fxLaneCount)
                                    onIntent(EditorIntent.MoveSelectedEffect(toStart, toLane))
                                }
                                fxMovePx = 0f
                                fxMoveY = 0f
                            },
                            onDragCancel = {
                                fxMovePx = 0f
                                fxMoveY = 0f
                            },
                            onDrag = { change, drag ->
                                change.consume()
                                fxMovePx = (fxMovePx + drag.x).coerceAtLeast(-startPx)
                                fxMoveY += drag.y
                            },
                        )
                    },
            )

            // Left handle: shrink (start↑, dur↓) up to min width; extend (start↓,
            // dur↑) down to the timeline origin (start = 0).
            Box(
                Modifier
                    .offset { IntOffset(selLeft.roundToInt(), effTop.roundToInt()) }
                    .size(HandleW, rowHdp)
                    .clip(leftHandleShape)
                    .background(StudioColors.SelectionBorder)
                    .pointerInput(keys = fxKey) {
                        detectDragGestures(
                            onDragEnd = {
                                commitEffectTrim(selFx, fxTrimLeftPx, pxPerUs, left = true, onIntent)
                                fxTrimLeftPx = 0f
                            },
                            onDrag = { change, drag ->
                                change.consume()
                                fxTrimLeftPx = (fxTrimLeftPx + drag.x)
                                    .coerceIn(-startPx, baseW - minWpx)
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) { TrimGrip() }

            // Right handle: shrink (dur↓) to min width; extend (dur↑) freely (an
            // effect has no source end to stop at, unlike a clip).
            Box(
                Modifier
                    .offset { IntOffset((left + width - sealPx).roundToInt(), effTop.roundToInt()) }
                    .size(HandleW, rowHdp)
                    .clip(rightHandleShape)
                    .background(StudioColors.SelectionBorder)
                    .pointerInput(keys = fxKey) {
                        detectDragGestures(
                            onDragEnd = {
                                commitEffectTrim(selFx, fxTrimRightPx, pxPerUs, left = false, onIntent)
                                fxTrimRightPx = 0f
                            },
                            onDrag = { change, drag ->
                                change.consume()
                                fxTrimRightPx = (fxTrimRightPx + drag.x)
                                    .coerceAtLeast(-(baseW - minWpx))
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) { TrimGrip() }
        }
    }
}

// --- gesture commit helpers ------------------------------------------------

// Commit an Effect Segment trim drag (剪映 特效段裁剪): map the accumulated pixel
// delta on one edge back to a new [start, duration) and fire ONE undoable
// TrimSelectedEffect. ProjectEdit.TrimEffect re-clamps (start ≥ 0, min duration),
// so this only needs the raw arithmetic. Dragging the LEFT edge moves start and
// duration together; the RIGHT edge moves duration only.
private fun commitEffectTrim(
    seg: com.example.audio_video_framework_demo.studio.model.EffectSegment,
    dxPx: Float, pxPerUs: Float, left: Boolean, onIntent: (EditorIntent) -> Unit,
) {
    if (pxPerUs <= 0f) return
    val dUs = (dxPx / pxPerUs).toLong()
    val newStart = if (left) seg.startUs + dUs else seg.startUs
    val newDur = if (left) seg.durationUs - dUs else seg.durationUs + dUs
    onIntent(EditorIntent.TrimSelectedEffect(newStartUs = newStart, newDurationUs = newDur))
}

/**
 * Wrap [ClipTrimMath.preview] as the engine intent that makes the Filmstrip band
 * follow the finger (剪映 跟手). The geometry (pin the non-dragged edge, still vs
 * media, clamps) lives in ClipTrimMath so preview / commit / clamps can't drift;
 * here we only adapt the value to [EditorIntent.SetFilmstripTrim] and log it.
 */
private fun filmTrimPreview(
    clip: EditClip, dxPx: Float, pxPerUs: Float, left: Boolean,
): EditorIntent.SetFilmstripTrim {
    val p = ClipTrimMath.preview(clip, dxPx, pxPerUs, left)
    AvfLog.info(FILM_TAG, "trimPrev ${if (left) "L" else "R"} dxPx=$dxPx " +
        "start=${clip.timelineStartUs}->${p.startUs} in=${clip.sourceInUs}->${p.sourceInUs} " +
        "out=${clip.effectiveSourceOutUs}->${p.sourceOutUs} still=${p.stillDurationUs} oldEnd=${clip.timelineEndUs}")
    return EditorIntent.SetFilmstripTrim(
        clipId = clip.id, active = true,
        startUs = p.startUs, sourceInUs = p.sourceInUs,
        sourceOutUs = p.sourceOutUs, stillDurationUs = p.stillDurationUs, speed = p.speed,
    )
}

// Both handles commit through ClipTrimMath.commit (the same geometry the live
// preview and clamps read), then map its result to the undoable edit intent.
private fun commitTrim(clip: EditClip, dxPx: Float, pxPerUs: Float, left: Boolean, onIntent: (EditorIntent) -> Unit) {
    when (val c = ClipTrimMath.commit(clip, dxPx, pxPerUs, left)) {
        is ClipTrimMath.Commit.Move -> onIntent(EditorIntent.MoveSelected(c.startUs))
        is ClipTrimMath.Commit.Trim -> onIntent(EditorIntent.TrimSelected(c.sourceInUs, c.sourceOutUs))
    }
}

private fun commitLeftTrim(clip: EditClip, dxPx: Float, pxPerUs: Float, onIntent: (EditorIntent) -> Unit) =
    commitTrim(clip, dxPx, pxPerUs, left = true, onIntent = onIntent)

private fun commitRightTrim(clip: EditClip, dxPx: Float, pxPerUs: Float, onIntent: (EditorIntent) -> Unit) =
    commitTrim(clip, dxPx, pxPerUs, left = false, onIntent = onIntent)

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
    reversing: Boolean = false,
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
    // 倒放 marker (剪映 倒放, avf ADR-0031): a small Accent pill in the clip's
    // top-left so a reversed clip reads as reversed on the timeline at a glance.
    // While the reversed rendition is materializing in the background (non-blocking),
    // the pill is drawn as a hollow Accent outline (「倒放中」) and turns solid once
    // the clip auto-swaps to reversed.
    if (widthPx > 20f) {
        if (clip.reversed) {
            drawRoundRectCompat(StudioColors.Accent, leftX + 6f, top + 6f, 20f, 14f, 4f)
        } else if (reversing) {
            drawRoundRectCompat(StudioColors.Accent.copy(alpha = 0.5f), leftX + 6f, top + 6f, 20f, 14f, 4f, fill = false, stroke = 2f)
        }
    }
    // NB: the selection frame is NOT drawn here. It is a live composable overlay
    // (frame border + trim handles) so a trim drag extends the WHOLE frame with
    // the handle instead of leaving a detached, static Canvas border behind.
}

private fun drawTextClipBlock(
    scope: DrawScope, clip: EditClip, leftX: Float, widthPx: Float,
    top: Float, heightPx: Float, selected: Boolean,
) = with(scope) {
    if (leftX + widthPx < 0f || leftX > size.width) return@with
    drawRoundRectCompat(StudioColors.TrackText, leftX, top, widthPx, heightPx, 6f)
    // Selection frame is a live composable overlay (see the trim-handle block).
}

// An Effect Segment block on the Effect Lane (特效轨, 剪映 画面特效): a purple
// rounded pill carrying the effect's Chinese label. Selection is shown by the
// white trim-handle frame overlay (like a clip), NOT an inline ring here.
private fun drawEffectSegmentBlock(
    scope: DrawScope, label: String, leftX: Float, widthPx: Float,
    top: Float, heightPx: Float, density: Density,
) = with(scope) {
    if (leftX + widthPx < 0f || leftX > size.width) return@with
    drawRoundRectCompat(EFFECT_BLOCK_COLOR, leftX, top, widthPx, heightPx, 6f)
    if (widthPx > 26f) {
        val paint = Paint().apply {
            color = Color.White.toArgb()
            textSize = with(density) { 11.dp.toPx() }
            isAntiAlias = true
        }
        val ty = top + heightPx / 2f + with(density) { 4.dp.toPx() }
        drawContext.canvas.nativeCanvas.drawText(
            label, (leftX + 8f).coerceAtLeast(4f), ty, paint,
        )
    }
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

// A Transition Boundary chip (剪映 转场) centered on a main-track boundary: a small
// rounded square holding a bowtie glyph when a Transition is applied, else a faint
// "+" affordance to add one. An accent ring marks the selected boundary.
private fun drawTransitionChip(
    scope: DrawScope, cx: Float, cy: Float, r: Float, active: Boolean, selected: Boolean,
) = with(scope) {
    // 剪映 转场按钮: 白底圆角方块 + 黑色图标。无转场画一条竖线「|」(点一下加转场),
    // 已加转场画黑色蝶结「⋈」; 选中时外圈描一层高亮蓝环。`r` = 半径(按胶片带高
    // 自适应, 由调用处传入), 图标 / 圆角 / 描边全部随 r 等比缩放。
    val corner = r * 0.42f
    // Soft drop shadow so the white chip separates from the bright filmstrip.
    drawRoundRectCompat(Color(0x40000000), cx - r, cy - r + r * 0.14f, r * 2, r * 2, corner)
    drawRoundRectCompat(Color.White, cx - r, cy - r, r * 2, r * 2, corner)
    if (selected) {
        val o = r * 0.11f
        drawRoundRectCompat(
            StudioColors.Accent, cx - r - o, cy - r - o, r * 2 + o * 2, r * 2 + o * 2, corner + o,
            fill = false, stroke = r * 0.16f,
        )
    }
    val glyph = Color(0xFF1C1C1E)
    if (active) {
        // Bowtie ▷◁ (two triangles meeting at the centre) = a transition sits here.
        val g = r * 0.5f
        val p = androidx.compose.ui.graphics.Path().apply {
            moveTo(cx - g, cy - g); lineTo(cx, cy); lineTo(cx - g, cy + g); close()
            moveTo(cx + g, cy - g); lineTo(cx, cy); lineTo(cx + g, cy + g); close()
        }
        drawPath(p, glyph)
    } else {
        // Empty boundary: a slim vertical bar (剪映 默认边界，点一下加转场).
        val h = r * 0.55f
        drawLine(glyph, Offset(cx, cy - h), Offset(cx, cy + h), strokeWidth = r * 0.2f)
    }
}

// The light-grey vertical pill inside each white trim handle (剪映 grip). Height
// tracks the handle so it scales between the tall video band and the shorter
// overlay/text lanes.
@Composable
private fun TrimGrip() {
    Box(
        Modifier
            .fillMaxHeight(0.42f)
            .width(3.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(Color(0xFFB8BCC2)),
    )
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
 * The engine's Filmstrip Surface (ADR-0044 / host ADR-0007) — an
 * [AndroidEmbeddedExternalSurface] whose [android.view.Surface] is handed to the
 * native FilmstripRenderer, which owns a second GL output in the shared-EGL group
 * and tiles Filmstrip Cache thumbnails into it.
 *
 * WHY Embedded (TextureView-level), not a z-ordered [android.view.SurfaceView]:
 * an Embedded surface composites IN-APP (HWUI), so the engine's thumbnails are
 * drawn into the SAME window buffer as the Compose overlay (ruler / selection /
 * playhead) and present as one atomic frame. A SurfaceView is an INDEPENDENT
 * SurfaceFlinger layer with its own buffer stream — the two layers get paired per
 * frame by the system on differing, wobbling latencies, so the thumbnails drift
 * against the ruler frame-to-frame (the visible "jitter" during scrub/playback).
 * Same-window composition welds their relative position, killing the jitter. Cost:
 * a TextureView is ~1 frame behind (a STABLE offset, not jitter) and pays an extra
 * in-app composite — negligible for a filmstrip (not 60fps video). See host
 * ADR-0007 §1, which chose this from the start.
 *
 * isOpaque = false: the engine clears transparent and draws only opaque thumbnail
 * quads, so gaps / before-start / after-end let the Compose timeline background
 * show through instead of an opaque band overhanging the clip.
 *
 * Lifecycle mirrors the preview surface: attach on create/change, detach (null)
 * on destroy; the renderer swaps its EGL window on its own render thread.
 */
@Composable
private fun FilmstripSurface(
    target: Int,
    onIntent: (EditorIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cb = rememberUpdatedState(onIntent)
    AndroidEmbeddedExternalSurface(
        modifier = modifier,
        isOpaque = false,
    ) {
        onSurface { surface, _, _ ->
            cb.value(EditorIntent.SetFilmstripSurface(target, surface))
            surface.onChanged { _, _ ->
                cb.value(EditorIntent.SetFilmstripSurface(target, surface))
            }
            surface.onDestroyed {
                cb.value(EditorIntent.SetFilmstripSurface(target, null))
            }
        }
    }
}
