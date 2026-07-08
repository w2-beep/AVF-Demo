package com.example.audio_video_framework_demo.studio.model

/**
 * Canvas Ratio (画布比例, CONTEXT.md) — the host presentation of the engine's
 * Project Resolution as a 剪映-style aspect-ratio choice. Pure, host-testable
 * value logic (feature-workflow §2): no Android / engine types, just the ratio
 * list and the ratio → `projectWidth × projectHeight` mapping.
 *
 * ONE sizing rule for every preset: the LONGER edge is fixed at [LONG_EDGE] and
 * both dims are rounded to even (H.264), so the default 9:16 project stays exactly
 * `720×1280`. A ratio is fully captured by the resulting width/height on
 * [EditProject] — there is no separate stored "ratio" field; the active choice is
 * recovered by matching dims (see [activeOf]).
 */
enum class CanvasRatio(val label: String, val w: Int, val h: Int) {
    // 原始 (Original) is resolved from content, not a fixed w:h — see [originalSize];
    // its enum w/h are 0 sentinels and never used for sizing.
    ORIGINAL("原始", 0, 0),
    R9_16("9:16", 9, 16),
    R16_9("16:9", 16, 9),
    R1_1("1:1", 1, 1),
    R4_3("4:3", 4, 3),
    R3_4("3:4", 3, 4),
    R2_35_1("2.35:1", 235, 100);

    companion object {
        /** The fixed longer edge every preset is sized against. */
        const val LONG_EDGE = 1280

        /** The 比例 tab order (剪映 mobile 比例 tab). */
        val presets: List<CanvasRatio> = listOf(
            ORIGINAL, R9_16, R16_9, R1_1, R4_3, R3_4, R2_35_1,
        )

        /** Round to the nearest even integer ≥ 2 (H.264 needs even dims). */
        private fun even(v: Int): Int = (v.coerceAtLeast(2) / 2) * 2

        /**
         * Concrete `(width, height)` for a fixed-ratio preset: the longer edge is
         * [LONG_EDGE], the shorter derived from the ratio, both even. Not for
         * [ORIGINAL] (content-derived — use [originalSize]); calling it with
         * ORIGINAL returns the default 9:16 as a safe fallback.
         */
        fun sizeOf(ratio: CanvasRatio): Pair<Int, Int> {
            if (ratio == ORIGINAL) return sizeForAspect(9, 16)
            return sizeForAspect(ratio.w, ratio.h)
        }

        /**
         * Size an arbitrary `rw:rh` aspect to the [LONG_EDGE]-on-the-longer-edge,
         * even-rounded convention. Degenerate (≤0) inputs fall back to 9:16.
         */
        fun sizeForAspect(rw: Int, rh: Int): Pair<Int, Int> {
            if (rw <= 0 || rh <= 0) return sizeForAspect(9, 16)
            return if (rw >= rh) {
                even(LONG_EDGE) to even((LONG_EDGE.toLong() * rh / rw).toInt())
            } else {
                even((LONG_EDGE.toLong() * rw / rh).toInt()) to even(LONG_EDGE)
            }
        }

        /**
         * 原始 (Original): a ONE-SHOT size from the main video track's first clip's
         * source aspect, normalized by [sizeForAspect]. Returns null when the source
         * dims are unknown (not yet probed) — the caller then keeps the current
         * ratio rather than guessing.
         */
        fun originalSize(project: EditProject): Pair<Int, Int>? {
            val first = project.mainVideoTrack?.sortedClips?.firstOrNull() ?: return null
            if (first.sourceWidth <= 0 || first.sourceHeight <= 0) return null
            return sizeForAspect(first.sourceWidth, first.sourceHeight)
        }

        /**
         * The concrete `(width, height)` to apply when [ratio] is picked in the
         * project [project], given the current [curW]×[curH]. Fixed ratios use
         * [sizeOf]; [ORIGINAL] uses [originalSize] and falls back to the CURRENT
         * size when the source dims are unknown (no guess).
         */
        fun resolve(ratio: CanvasRatio, project: EditProject, curW: Int, curH: Int): Pair<Int, Int> =
            if (ratio == ORIGINAL) originalSize(project) ?: (curW to curH) else sizeOf(ratio)

        /**
         * The fixed-ratio preset whose computed dims match [width]×[height], or null
         * (a custom / 原始-derived size that matches no preset). Drives the panel's
         * active-chip highlight.
         */
        fun activeOf(width: Int, height: Int): CanvasRatio? =
            presets.firstOrNull { it != ORIGINAL && sizeOf(it) == (width to height) }
    }
}
