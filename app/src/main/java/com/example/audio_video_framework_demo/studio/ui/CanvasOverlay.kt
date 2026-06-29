package com.example.audio_video_framework_demo.studio.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import com.example.audio_video_framework_demo.studio.EditorIntent
import com.example.audio_video_framework_demo.studio.model.EditClip
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

// 剪映-style direct manipulation of a selected clip's Layout transform on the
// preview canvas (ADR-0003). The overlay sits exactly over the PreviewSurface
// (same letterboxed pane), so canvas-normalised translate maps 1:1 to pane px
// and the box hugs the aspect-fitted picture. Live transform is streamed to
// native every move; the final value commits on gesture end (no rebuild).

private const val MIN_SCALE = 0.1f
private const val MAX_SCALE = 10f
private const val SNAP_TRANSLATE = 0.02f   // canvas fraction within which tx/ty snap to centre
private const val SNAP_SCALE = 0.04f       // within which scale snaps to 1.0
private const val SNAP_ROT_DEG = 4f        // within which rotation snaps to 0/90/180/270
private const val HANDLE_HIT_PX = 56f      // touch radius around the bottom-right handle

private data class Xf(
    val scale: Float, val tx: Float, val ty: Float, val rot: Float,
    val guideX: Boolean = false, val guideY: Boolean = false,
)

/** Aspect-fit the source into the clip's dst rect within the pane (px). Returns
 *  the picture's rect at identity transform: [left, top, width, height]. */
private fun fittedRect(paneW: Float, paneH: Float, clip: EditClip): FloatArray {
    val dstL = clip.dstX * paneW
    val dstT = clip.dstY * paneH
    val dstW = clip.dstW * paneW
    val dstH = clip.dstH * paneH
    val sw = clip.sourceWidth
    val sh = clip.sourceHeight
    if (sw <= 0 || sh <= 0 || dstW <= 0f || dstH <= 0f) {
        return floatArrayOf(dstL, dstT, dstW, dstH)
    }
    val srcAspect = sw.toFloat() / sh
    val dstAspect = dstW / dstH
    val (fw, fh) = if (srcAspect > dstAspect) {
        dstW to dstW / srcAspect
    } else {
        dstH * srcAspect to dstH
    }
    return floatArrayOf(dstL + (dstW - fw) / 2f, dstT + (dstH - fh) / 2f, fw, fh)
}

private fun normalizeRot(deg: Float): Float {
    var r = deg % 360f
    if (r < 0f) r += 360f
    return r
}

private fun snap(scale: Float, tx: Float, ty: Float, rot: Float): Xf {
    val s = if (kotlin.math.abs(scale - 1f) < SNAP_SCALE) 1f else scale.coerceIn(MIN_SCALE, MAX_SCALE)
    val gx = kotlin.math.abs(tx) < SNAP_TRANSLATE
    val gy = kotlin.math.abs(ty) < SNAP_TRANSLATE
    val sx = if (gx) 0f else tx
    val sy = if (gy) 0f else ty
    val n = normalizeRot(rot)
    val nearest = floatArrayOf(0f, 90f, 180f, 270f, 360f).minBy { kotlin.math.abs(it - n) }
    val sr = if (kotlin.math.abs(nearest - n) < SNAP_ROT_DEG) (nearest % 360f) else n
    return Xf(s, sx, sy, sr, gx, gy)
}

@Composable
fun CanvasTransformOverlay(
    paneWidthPx: Float,
    paneHeightPx: Float,
    clip: EditClip,
    onIntent: (EditorIntent) -> Unit,
    modifier: Modifier = Modifier,
    // The pose to show: the clip's static transform, or — for a keyframed clip —
    // the Property Curve evaluated at the current playhead (demo ADR-0004), so the
    // box hugs the animated picture and a drag starts from the on-screen pose (no
    // jump). Defaults keep non-animated callers identical.
    seedScale: Float = clip.scale,
    seedTx: Float = clip.translateX,
    seedTy: Float = clip.translateY,
    seedRot: Float = clip.rotationDeg,
) {
    var scale by remember(clip.id) { mutableFloatStateOf(seedScale) }
    var tx by remember(clip.id) { mutableFloatStateOf(seedTx) }
    var ty by remember(clip.id) { mutableFloatStateOf(seedTy) }
    var rot by remember(clip.id) { mutableFloatStateOf(seedRot) }
    var dragging by remember(clip.id) { mutableStateOf(false) }
    var guideX by remember(clip.id) { mutableStateOf(false) }
    var guideY by remember(clip.id) { mutableStateOf(false) }

    // Re-seed from the resolved pose when not actively dragging (undo / external
    // commit / playhead moved along an animated curve).
    LaunchedEffect(seedScale, seedTx, seedTy, seedRot) {
        if (!dragging) {
            scale = seedScale; tx = seedTx; ty = seedTy; rot = seedRot
        }
    }

    val base = fittedRect(paneWidthPx, paneHeightPx, clip)

    // The box is drawn from the SNAPPED transform; the scale/tx/ty/rot states are
    // the RAW accumulators (never snapped in place, so small gestures still build
    // up — snapping only adjusts the value that is shown / sent to native).
    fun corners(): Array<Offset> {
        val sp = snap(scale, tx, ty, rot)
        val cx = base[0] + base[2] / 2f + sp.tx * paneWidthPx
        val cy = base[1] + base[3] / 2f + sp.ty * paneHeightPx
        val hw = base[2] / 2f * sp.scale
        val hh = base[3] / 2f * sp.scale
        val rad = Math.toRadians(sp.rot.toDouble())
        val cos = cos(rad).toFloat()
        val sin = sin(rad).toFloat()
        fun c(sx: Float, sy: Float): Offset {
            val x = sx * hw
            val y = sy * hh
            return Offset(cx + x * cos - y * sin, cy + x * sin + y * cos)
        }
        // TL, TR, BR, BL
        return arrayOf(c(-1f, -1f), c(1f, -1f), c(1f, 1f), c(-1f, 1f))
    }

    Box(
        modifier.pointerInput(clip.id, paneWidthPx, paneHeightPx) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val br = corners()[2]
                val onHandle = hypot(down.position.x - br.x, down.position.y - br.y) <= HANDLE_HIT_PX
                dragging = true
                // Captured at gesture start for the handle (scale+rotate) path.
                val cx0 = base[0] + base[2] / 2f + tx * paneWidthPx
                val cy0 = base[1] + base[3] / 2f + ty * paneHeightPx
                val v0 = Offset(down.position.x - cx0, down.position.y - cy0)
                val r0 = hypot(v0.x, v0.y).coerceAtLeast(1f)
                val a0 = atan2(v0.y.toDouble(), v0.x.toDouble())
                val scale0 = scale
                val rot0 = rot
                do {
                    val e = awaitPointerEvent()
                    if (onHandle) {
                        // Single-finger handle: scale + rotate about the box centre,
                        // computed from the values captured at gesture start (so it
                        // doesn't feed back on itself).
                        val p = e.changes.first().position
                        val v = Offset(p.x - cx0, p.y - cy0)
                        val r = hypot(v.x, v.y).coerceAtLeast(1f)
                        val a = atan2(v.y.toDouble(), v.x.toDouble())
                        scale = (scale0 * (r / r0)).coerceIn(MIN_SCALE, MAX_SCALE)  // raw
                        rot = rot0 + Math.toDegrees(a - a0).toFloat()              // raw
                        val sp = snap(scale, tx, ty, rot)
                        onIntent(EditorIntent.TransformLive(sp.scale, sp.tx, sp.ty, sp.rot))
                        e.changes.forEach { it.consume() }
                    } else {
                        val pan = e.calculatePan()
                        val zoom = e.calculateZoom()
                        val rotation = e.calculateRotation()
                        if (pan != Offset.Zero || zoom != 1f || rotation != 0f) {
                            // Accumulate RAW (unsnapped) so sub-threshold moves build.
                            scale = (scale * zoom).coerceIn(MIN_SCALE, MAX_SCALE)
                            tx += pan.x / paneWidthPx
                            ty += pan.y / paneHeightPx
                            rot += rotation
                            val sp = snap(scale, tx, ty, rot)
                            guideX = sp.guideX; guideY = sp.guideY
                            onIntent(EditorIntent.TransformLive(sp.scale, sp.tx, sp.ty, sp.rot))
                            e.changes.forEach { it.consume() }
                        }
                    }
                } while (e.changes.any { it.pressed })
                dragging = false; guideX = false; guideY = false
                val fin = snap(scale, tx, ty, rot)
                onIntent(EditorIntent.TransformCommit(fin.scale, fin.tx, fin.ty, fin.rot))
            }
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val c = corners()
            val accent = Color(0xFF4DA3FF)
            // Centre snap guides.
            if (guideX) {
                drawLine(Color(0xFFFFD54F), Offset(size.width / 2f, 0f), Offset(size.width / 2f, size.height), strokeWidth = 2f)
            }
            if (guideY) {
                drawLine(Color(0xFFFFD54F), Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = 2f)
            }
            // Selection border (TL-TR-BR-BL-TL).
            for (i in 0 until 4) {
                drawLine(accent, c[i], c[(i + 1) % 4], strokeWidth = 3f)
            }
            // Corner dots.
            for (p in c) drawCircle(accent, radius = 6f, center = p)
            // Bottom-right scale+rotate handle (slightly larger).
            drawCircle(Color.White, radius = 16f, center = c[2])
            drawCircle(accent, radius = 16f, center = c[2], style = Stroke(width = 3f))
        }
    }
}
