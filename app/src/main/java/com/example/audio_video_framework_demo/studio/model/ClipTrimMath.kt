package com.example.audio_video_framework_demo.studio.model

/**
 * Pure 剪映-style trim geometry for a single [EditClip] — the ONE place that maps a
 * trim-handle drag (timeline px) onto clip placement. Preview (跟手), commit and the
 * handle clamps all read from here, so their math can never drift apart again (the
 * bug where a stale copy re-based off the untrimmed source lived exactly because
 * these three derivations were hand-written in three places). Host-testable value
 * logic (feature-workflow §2): no Android / Compose / engine types, just Longs and
 * a px-per-us scale — the platform layer is a thin adapter over this.
 *
 * All `*Px` are TIMELINE px (the space the drag accumulates in); `pxPerUs` converts
 * px↔timeline-us. Source-time offsets scale by `speed` (timeline-us · speed =
 * source-us). A still (Text / Image / Freeze) has no source window, so it stretches
 * its [EditClip.stillDurationUs] span instead of moving a source out-point.
 */
object ClipTrimMath {
    /** Smallest clip a trim may leave (matches applyTrim's floor). */
    const val MIN_CLIP_US = 100_000L

    /** Sentinel for "no value" in a [Preview] field the engine should ignore. */
    const val NONE = -1L

    private fun EditClip.trimSpeed(): Double = if (speed > 0f) speed.toDouble() else 1.0

    // --- handle clamps -------------------------------------------------------

    /**
     * How far each handle may travel, in TIMELINE px. A handle stops at the
     * material's edge (剪映): a media clip can't extend past its SOURCE (pulling
     * `out` beyond sourceDuration / `in` below 0 only tiles the last cached frame →
     * junk "冒出来"); a still has no source so it stretches freely, capped only by
     * the timeline origin and [MIN_CLIP_US]. [leftExtendPx] is also bounded by the
     * timeline origin so the clip's start can't go negative.
     */
    data class Clamps(
        val leftExtendPx: Float,
        val rightExtendPx: Float,
        val maxShrinkPx: Float,
    )

    fun clamps(clip: EditClip, pxPerUs: Float): Clamps {
        val trimSpeed = clip.trimSpeed()
        val maxShrinkPx = (clip.timelineDurationUs - MIN_CLIP_US).coerceAtLeast(0L)
            .toFloat() * pxPerUs
        val rightExtendPx = if (clip.isStill || clip.sourceDurationUs <= 0) {
            Float.MAX_VALUE
        } else {
            ((clip.sourceDurationUs - clip.effectiveSourceOutUs).coerceAtLeast(0L)
                .toDouble() / trimSpeed).toFloat() * pxPerUs
        }
        val leftExtendBySrcPx = if (clip.isStill) {
            Float.MAX_VALUE
        } else {
            (clip.sourceInUs.toDouble() / trimSpeed).toFloat() * pxPerUs
        }
        val leftExtendPx = minOf(leftExtendBySrcPx, clip.timelineStartUs.toFloat() * pxPerUs)
        return Clamps(leftExtendPx = leftExtendPx, rightExtendPx = rightExtendPx, maxShrinkPx = maxShrinkPx)
    }

    // --- live preview (跟手) --------------------------------------------------

    /**
     * The live placement to feed the Filmstrip band so it follows the finger. Pins
     * the NON-dragged edge: a left drag moves start + in together (right edge put),
     * a right drag moves only the out-point (left edge put). [sourceOutUs] / [stillDurationUs]
     * carry [NONE] when they don't apply, matching the engine's "none" sentinel.
     */
    data class Preview(
        val startUs: Long,
        val sourceInUs: Long,
        val sourceOutUs: Long,
        val stillDurationUs: Long,
        val speed: Double,
    )

    fun preview(clip: EditClip, dxPx: Float, pxPerUs: Float, left: Boolean): Preview {
        val dxUs = TimelineGrid.snapDeltaUs((dxPx / pxPerUs).toLong())
        val speed = clip.trimSpeed()
        val minClipUs = TimelineGrid.quantizeDurationUs(MIN_CLIP_US)
        return when {
            clip.isStill && left -> Preview(
                startUs = TimelineGrid.snapUs((clip.timelineStartUs + dxUs).coerceAtLeast(0L)),
                sourceInUs = clip.sourceInUs, sourceOutUs = NONE,
                stillDurationUs = TimelineGrid.quantizeDurationUs(
                    (clip.stillDurationUs - dxUs).coerceAtLeast(minClipUs)
                ),
                speed = speed,
            )
            clip.isStill -> Preview(
                startUs = clip.timelineStartUs,
                sourceInUs = clip.sourceInUs, sourceOutUs = NONE,
                stillDurationUs = TimelineGrid.quantizeDurationUs(
                    (clip.stillDurationUs + dxUs).coerceAtLeast(minClipUs)
                ),
                speed = speed,
            )
            left -> Preview(
                startUs = TimelineGrid.snapUs((clip.timelineStartUs + dxUs).coerceAtLeast(0L)),
                sourceInUs = (clip.sourceInUs + (dxUs * speed).toLong()).coerceAtLeast(0L),
                sourceOutUs = clip.effectiveSourceOutUs, stillDurationUs = NONE,
                speed = speed,
            )
            else -> Preview(
                startUs = clip.timelineStartUs, sourceInUs = clip.sourceInUs,
                sourceOutUs = (clip.effectiveSourceOutUs + (dxUs * speed).toLong())
                    .coerceAtLeast(clip.sourceInUs + minClipUs),
                stillDurationUs = NONE, speed = speed,
            )
        }
    }

    // --- commit (drag release → undoable edit) -------------------------------

    /** The undoable edit a released trim commits to. */
    sealed interface Commit {
        /** A still's left edge just moves the clip's start (span unchanged). */
        data class Move(val startUs: Long) : Commit

        /** Re-trim to [sourceInUs, sourceOutUs]; for a still these carry
         *  [0, newDurationUs] (applyTrim reads the difference as the new span). */
        data class Trim(val sourceInUs: Long, val sourceOutUs: Long) : Commit
    }

    fun commit(clip: EditClip, dxPx: Float, pxPerUs: Float, left: Boolean): Commit {
        val dxUs = TimelineGrid.snapDeltaUs((dxPx / pxPerUs).toLong())
        // Double (not Float clip.speed) so commit's source math matches [preview]'s
        // to the microsecond — a Float/Double split is what let them drift before.
        val speed = clip.trimSpeed()
        val minClipUs = TimelineGrid.quantizeDurationUs(MIN_CLIP_US)
        return when {
            clip.isStill && left ->
            Commit.Move(TimelineGrid.snapUs((clip.timelineStartUs + dxUs).coerceAtLeast(0L)))
            clip.isStill ->
            Commit.Trim(
                0L,
                TimelineGrid.quantizeDurationUs((clip.stillDurationUs + dxUs).coerceAtLeast(minClipUs)),
            )
            left ->
                Commit.Trim(
                    (clip.sourceInUs + (dxUs * speed).toLong()).coerceAtLeast(0L),
                    clip.effectiveSourceOutUs,
                )
            else ->
                Commit.Trim(
                    clip.sourceInUs,
                    (clip.effectiveSourceOutUs + (dxUs * speed).toLong())
                        .coerceAtLeast(clip.sourceInUs + minClipUs),
                )
        }
    }
}
