package com.example.audio_video_framework_demo.studio.model

/**
 * The host-side catalogue of the engine's built-in Effect Definitions (avf
 * ADR-0046 / effect_shaders.h): 剪映-style Chinese labels + the mapping from the
 * normalised 强度 slider [0,1] to each effect's primary GLSL param.
 *
 * The names MUST match the native `builtin_effects()` table exactly (they cross
 * JNI as EffectInstance.name). [primary] declares which uniform the 强度 slider
 * drives and its value range; the slider is normalised so intensity 0 → [lo],
 * 1 → [hi] (lo may exceed hi, e.g. 马赛克, where more 强度 means fewer, blockier
 * cells). An effect with no [primary] (反色) shows no slider.
 */
data class EffectDef(
    val name: String,
    val label: String,
    val primary: PrimaryParam?,
) {
    /** Slider value at import (the native default, back-mapped to [0,1]). */
    val defaultIntensity: Float get() = primary?.defaultIntensity ?: 1f
}

data class PrimaryParam(
    val key: String,      // GLSL uniform, e.g. "u_intensity"
    val lo: Float,        // value at intensity 0
    val hi: Float,        // value at intensity 1
    val default: Float,   // the native default value
) {
    /** Map a normalised 强度 [0,1] to the concrete param value. */
    fun valueAt(intensity: Float): Float {
        val t = intensity.coerceIn(0f, 1f)
        return lo + (hi - lo) * t
    }

    /** Back-map the native default value to a normalised 强度 [0,1]. */
    val defaultIntensity: Float
        get() = if (hi == lo) 1f else ((default - lo) / (hi - lo)).coerceIn(0f, 1f)
}

object EffectCatalog {
    // Order = the 特效 panel grid order. Existing (黑白/反色) first, then the new
    // 剪映 static effects, then the time-driven ones (avf ADR-0046).
    val all: List<EffectDef> = listOf(
        EffectDef("grayscale", "黑白", PrimaryParam("u_intensity", 0f, 1f, 1f)),
        EffectDef("invert", "反色", null),
        EffectDef("vignette", "暗角", PrimaryParam("u_intensity", 0f, 1f, 0.6f)),
        EffectDef("blur", "模糊", PrimaryParam("u_radius", 0f, 0.02f, 0.004f)),
        EffectDef("sharpen", "锐化", PrimaryParam("u_amount", 0f, 3f, 1f)),
        // 马赛克: more 强度 = fewer, blockier cells → lo>hi (subtle at 0, blocky at 1).
        EffectDef("mosaic", "马赛克", PrimaryParam("u_blocks", 120f, 12f, 48f)),
        EffectDef("chromatic", "色差", PrimaryParam("u_amount", 0f, 0.02f, 0.006f)),
        EffectDef("retro", "复古", PrimaryParam("u_intensity", 0f, 1f, 1f)),
        EffectDef("strobe", "频闪", PrimaryParam("u_rate", 1f, 20f, 8f)),
        EffectDef("shake", "抖动", PrimaryParam("u_amp", 0f, 0.04f, 0.012f)),
        EffectDef("pulse", "心跳", PrimaryParam("u_amp", 0f, 0.15f, 0.06f)),
    )

    private val byName: Map<String, EffectDef> = all.associateBy { it.name }

    fun def(name: String): EffectDef? = byName[name]

    fun label(name: String): String = byName[name]?.label ?: name

    /** The concrete (paramKey, value) an [EffectSegment]'s 强度 maps to, or null
     *  when the effect has no adjustable primary param (反色). */
    fun paramFor(name: String, intensity: Float): Pair<String, Float>? {
        val p = byName[name]?.primary ?: return null
        return p.key to p.valueAt(intensity)
    }
}
