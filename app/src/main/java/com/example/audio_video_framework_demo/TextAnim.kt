package com.example.audio_video_framework_demo

/**
 * TextAnim — per-glyph entrance animation for a Text Clip (issue 0038, ADR-0038;
 * core: avf::TextAnim). Five curve channels evaluated at each glyph's local time
 * (= clip-relative time - staggerStepUs * stagger_index) plus a single
 * staggerStepUs phase-shift between consecutive glyphs in reading order.
 *
 * Curves are passed as `Pair<Long, Float>` lists of (sourceTimeUs, value)
 * keyframes — empty list ⇒ "use the static fallback" (1.0 for opacity / scale,
 * 0 for everything else). Empty TextAnim() ⇒ ADR-0036 §8 static cache fast path
 * inside the Text Pass; non-empty ⇒ re-rasterised per frame.
 *
 * Pair with [NativeEditor.stageTextAnim] before [NativeEditor.addTextClip] to
 * give the next Text Clip per-glyph motion. The 剪映-style presets in
 * [Presets] are the demo's quick library.
 */
data class TextAnim(
    val opacityKeys: List<Pair<Long, Float>> = emptyList(),
    val scaleKeys: List<Pair<Long, Float>> = emptyList(),
    val translateXKeys: List<Pair<Long, Float>> = emptyList(),
    val translateYKeys: List<Pair<Long, Float>> = emptyList(),
    val rotationKeys: List<Pair<Long, Float>> = emptyList(),
    val staggerStepUs: Long = 0L,
) {
    /** True when every channel is empty — the whole anim is a visual no-op, so
     *  the Text Pass takes the ADR-0036 §8 static cache fast path. Mirrors core
     *  avf::TextAnim::empty(): staggerStepUs is deliberately excluded, because
     *  with all curves empty every glyph evaluates to identity regardless of its
     *  phase-shifted local time — a stagger-only anim still animates nothing. */
    fun isEmpty(): Boolean =
        opacityKeys.isEmpty() && scaleKeys.isEmpty() &&
            translateXKeys.isEmpty() && translateYKeys.isEmpty() &&
            rotationKeys.isEmpty()

    /** A few 剪映 entrance presets, each parameterised so the Spinner UI can
     *  tweak feel without rewriting curves. Times are milliseconds; the helpers
     *  convert to microseconds before staging. */
    object Presets {
        /** Typewriter (打字机): hard cut to fully-visible per glyph, one glyph
         *  every [staggerMs] milliseconds. */
        fun typewriter(staggerMs: Int = 80): TextAnim = TextAnim(
            opacityKeys = listOf(0L to 0.0f, 1_000L to 1.0f),  // sharp step
            staggerStepUs = staggerMs * 1_000L,
        )

        /** Pop-in (弹入): fade in + scale-up over [durMs] ms per glyph, staggered. */
        fun popIn(staggerMs: Int = 60, durMs: Int = 280): TextAnim {
            val dUs = durMs * 1_000L
            return TextAnim(
                opacityKeys = listOf(0L to 0.0f, dUs to 1.0f),
                scaleKeys   = listOf(0L to 0.4f, dUs to 1.0f),
                staggerStepUs = staggerMs * 1_000L,
            )
        }

        /** Drop-down (上下弹): fade + translate-Y from above per glyph, staggered. */
        fun dropDown(staggerMs: Int = 70, durMs: Int = 320,
                     fromYEm: Float = -0.5f): TextAnim {
            val dUs = durMs * 1_000L
            return TextAnim(
                opacityKeys    = listOf(0L to 0.0f, dUs to 1.0f),
                translateYKeys = listOf(0L to fromYEm, dUs to 0.0f),
                staggerStepUs  = staggerMs * 1_000L,
            )
        }
    }

    companion object {
        // TextAnim channel ordinals; match StagedTextAnimKey.channel in
        // native_editor.cc and the indices in avf::TextAnim.
        const val CHANNEL_OPACITY = 0
        const val CHANNEL_SCALE = 1
        const val CHANNEL_TRANSLATE_X = 2
        const val CHANNEL_TRANSLATE_Y = 3
        const val CHANNEL_ROTATION = 4
    }
}
