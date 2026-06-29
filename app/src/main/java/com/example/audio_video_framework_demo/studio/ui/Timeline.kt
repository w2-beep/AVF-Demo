package com.example.audio_video_framework_demo.studio.ui

import android.graphics.Paint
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.audio_video_framework_demo.studio.EditorIntent
import com.example.audio_video_framework_demo.studio.StudioUiState
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.EditTrack
import com.example.audio_video_framework_demo.studio.model.TrackKind
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull

private val RulerH = 26.dp
private val VideoH = 58.dp
private val AudioH = 18.dp
private val TextRowH = 30.dp
private val HandleW = 18.dp
private val LaneGap = 4.dp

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
    val textTracks = remember(state.project) { state.project.tracks.filter { it.kind == TrackKind.Text } }

    // Latest values for gesture callbacks, so the scrub/zoom pointerInput does NOT
    // restart mid-drag (keying it on playhead/pps would cancel the live gesture
    // and the preview would only move one frame). Read .value inside callbacks.
    val playheadState = rememberUpdatedState(state.playheadUs)
    val ppsState = rememberUpdatedState(pps)
    val durationState = rememberUpdatedState(state.durationUs)
    // Fresh values for the single scrub/move arbiter (keyed on Unit so the live
    // gesture never restarts mid-drag).
    val tracksState = rememberUpdatedState(state.project.tracks)
    val textTracksState = rememberUpdatedState(textTracks)
    val selectedIdState = rememberUpdatedState(state.selectedClipId)
    val selectedClipState = rememberUpdatedState(state.selectedClip)

    // Live gesture previews (committed on release so the canvas stays cheap).
    var dragOffsetPx by remember { mutableStateOf(0f) }
    var trimLeftPx by remember { mutableStateOf(0f) }
    var trimRightPx by remember { mutableStateOf(0f) }

    BoxWithConstraints(modifier) {
        val widthPx = with(density) { maxWidth.toPx() }
        val centerX = widthPx / 2f
        val rulerPx = with(density) { RulerH.toPx() }
        val videoTop = rulerPx
        val videoPx = with(density) { VideoH.toPx() }
        val audioTop = videoTop + videoPx
        val audioPx = with(density) { AudioH.toPx() }
        val textTop = audioTop + audioPx + with(density) { LaneGap.toPx() }
        val textRowPx = with(density) { TextRowH.toPx() }

        fun usToX(us: Long) = centerX + (us - playheadUs) * pxPerUs

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                // SINGLE gesture arbiter for the whole timeline (no overlapping
                // gesture regions, so behaviour is deterministic everywhere):
                //   • pinch                -> zoom (px/s)
                //   • drag                 -> scrub (seek), committed on release
                //   • press-hold a SELECTED clip, THEN drag -> move that clip
                // The move branch is entered ONLY when the touch starts on the
                // already-selected clip AND the finger stays still past the
                // long-press timeout; any earlier movement is a scrub, so a
                // selected clip under the centre playhead never blocks scrubbing.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val pxPerUs0 = ppsState.value / 1_000_000f
                        val downUs = playheadState.value + ((down.position.x - centerX) / pxPerUs0).toLong()
                        val hit = hitTest(
                            tracksState.value, downUs, down.position.y,
                            videoTop, videoPx, textTop, textRowPx, textTracksState.value,
                        )
                        val onSelected = hit != null && hit.id == selectedIdState.value

                        var moveMode = false
                        if (onSelected) {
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

                        if (moveMode) {
                            var pressed = true
                            var dragY = 0f  // vertical accumulation for cross-lane (ADR-0005)
                            while (pressed) {
                                val e = awaitPointerEvent()
                                val pan = e.calculatePan()
                                if (pan.x != 0f || pan.y != 0f) {
                                    dragOffsetPx += pan.x
                                    dragY += pan.y
                                    e.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                                pressed = e.changes.any { it.pressed }
                            }
                            val s = selectedClipState.value
                            if (s != null) {
                                val newStartUs = (s.timelineStartUs + (dragOffsetPx / pxPerUs0).toLong()).coerceAtLeast(0L)
                                // 长按换轨 (ADR-0005): only overlay (still) clips cross
                                // lanes; the main video track stays a gapless spine.
                                if (s.isStill) {
                                    val finalY = down.position.y + dragY
                                    val srcId = tracksState.value.firstOrNull { t -> t.clips.any { it.id == s.id } }?.id
                                    val drop = resolveDrop(finalY, textTop, textRowPx, textTracksState.value)
                                    when {
                                        drop.newLane ->
                                            onIntent(EditorIntent.MoveClipToTrack(s.id, null, newStartUs))
                                        drop.trackId != null && drop.trackId != srcId ->
                                            onIntent(EditorIntent.MoveClipToTrack(s.id, drop.trackId, newStartUs))
                                        else ->
                                            onIntent(EditorIntent.MoveSelected(newStartUs))
                                    }
                                } else {
                                    onIntent(EditorIntent.MoveSelected(newStartUs))
                                }
                            }
                            dragOffsetPx = 0f
                        } else {
                            var liveUs = playheadState.value
                            var moved = false
                            var pressed = true
                            while (pressed) {
                                val event = awaitPointerEvent()
                                val zoom = event.calculateZoom()
                                if (zoom != 1f) {
                                    onIntent(EditorIntent.SetZoom((ppsState.value * zoom).coerceIn(20f, 320f)))
                                }
                                val panX = event.calculatePan().x
                                if (panX != 0f) {
                                    val curPxPerUs = ppsState.value / 1_000_000f
                                    liveUs = (liveUs - (panX / curPxPerUs).toLong())
                                        .coerceIn(0L, durationState.value.coerceAtLeast(0L))
                                    onIntent(EditorIntent.Seek(liveUs, interactive = true))
                                    moved = true
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                                pressed = event.changes.any { it.pressed }
                            }
                            if (moved) onIntent(EditorIntent.Seek(liveUs, interactive = false))
                        }
                    }
                }
                .pointerInput(state.project) {
                    detectTapGestures(
                        onTap = { pos ->
                            val pxPerUs0 = ppsState.value / 1_000_000f
                            val tappedUs = playheadState.value + ((pos.x - centerX) / pxPerUs0).toLong()
                            // A tap on a Keyframe diamond of the SELECTED clip seeks
                            // to it (so it can be edited / deleted); else it selects.
                            val sel = selectedClipState.value
                            val kfHit = sel?.let { s ->
                                val (rowTop, rowH) = rowOf(s, state.project.trackOf(s.id), videoTop, videoPx, textTop, textRowPx, textTracks)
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
                                val hit = hitTest(state.project.tracks, tappedUs, pos.y, videoTop, videoPx, textTop, textRowPx, textTracks)
                                onIntent(EditorIntent.Select(hit?.id))
                            }
                        },
                    )
                },
        ) {
            drawRuler(this, centerX, playheadUs, pxPerUs, rulerPx, density)

            // Video track + audio lane (audio = placeholder mirror of video clips).
            state.project.mainVideoTrack?.let { vt ->
                for (clip in vt.sortedClips) {
                    drawClipBlock(this, clip, usToX(clip.timelineStartUs), clip.timelineDurationUs * pxPerUs, videoTop, videoPx, state.selectedClipId == clip.id, thumbnails)
                    drawAudioLane(this, usToX(clip.timelineStartUs), clip.timelineDurationUs * pxPerUs, audioTop, audioPx)
                }
            }

            // Text tracks (stacked overlays).
            textTracks.forEachIndexed { i, tt ->
                val top = textTop + i * (textRowPx + 2f)
                for (clip in tt.sortedClips) {
                    drawTextClipBlock(this, clip, usToX(clip.timelineStartUs), clip.timelineDurationUs * pxPerUs, top, textRowPx, state.selectedClipId == clip.id)
                }
            }

            // Keyframe diamonds on the selected clip (剪映 关键帧, demo ADR-0004).
            state.selectedClip?.let { sel ->
                val (rowTop, rowH) = rowOf(sel, state.project.trackOf(sel.id), videoTop, videoPx, textTop, textRowPx, textTracks)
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

            // Fixed center playhead.
            drawRect(
                color = StudioColors.Playhead,
                topLeft = Offset(centerX - 1.5f, 0f),
                size = Size(3f, size.height),
            )
        }

        // --- Selected-clip overlays: move body + trim handles ---
        val sel = state.selectedClip
        if (sel != null) {
            val track = state.project.trackOf(sel.id)
            val (rowTop, rowH) = rowOf(sel, track, videoTop, videoPx, textTop, textRowPx, textTracks)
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
    textTracks: List<EditTrack>,
): DropTarget {
    textTracks.forEachIndexed { i, tt ->
        val top = textTop + i * (textRowPx + 2f)
        if (y in top..(top + textRowPx)) return DropTarget(tt.id, false)
    }
    // Below the last text lane → a new lane; above the text region → same lane.
    val lastBottom = textTop + textTracks.size * (textRowPx + 2f)
    return if (y > lastBottom) DropTarget(null, true) else DropTarget(null, false)
}

private fun hitTest(
    tracks: List<EditTrack>,
    atUs: Long,
    y: Float,
    videoTop: Float,
    videoPx: Float,
    textTop: Float,
    textRowPx: Float,
    textTracks: List<EditTrack>,
): EditClip? {
    if (y in videoTop..(videoTop + videoPx)) {
        return tracks.firstOrNull { it.kind == TrackKind.Video }
            ?.clips?.firstOrNull { atUs in it.timelineStartUs until it.timelineEndUs }
    }
    textTracks.forEachIndexed { i, tt ->
        val top = textTop + i * (textRowPx + 2f)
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
    textTracks: List<EditTrack>,
): Pair<Float, Float> {
    if (track == null || track.kind == TrackKind.Video) return videoTop to videoPx
    val idx = textTracks.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
    return (textTop + idx * (textRowPx + 2f)) to textRowPx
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
) = with(scope) {
    if (leftX + widthPx < 0f || leftX > size.width) return@with
    val tint = placeholderTint(clip.id)
    drawRoundRectCompat(tint, leftX, top, widthPx, heightPx, 8f)
    // Placeholder filmstrip: faint vertical frame separators (real thumbs later).
    val frameW = 40f
    var fx = leftX
    while (fx < leftX + widthPx) {
        drawLine(Color(0x22FFFFFF), Offset(fx, top), Offset(fx, top + heightPx), strokeWidth = 1f)
        fx += frameW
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

private fun drawAudioLane(scope: DrawScope, leftX: Float, widthPx: Float, top: Float, heightPx: Float) = with(scope) {
    if (leftX + widthPx < 0f || leftX > size.width) return@with
    drawRoundRectCompat(StudioColors.TrackAudio, leftX, top, widthPx, heightPx, 4f)
    // Placeholder waveform: a centred dotted line (real waveform later).
    val midY = top + heightPx / 2f
    var wx = leftX + 4f
    while (wx < leftX + widthPx - 4f) {
        drawLine(Color(0x55FFFFFF), Offset(wx, midY - 3f), Offset(wx, midY + 3f), strokeWidth = 1.5f)
        wx += 6f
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
