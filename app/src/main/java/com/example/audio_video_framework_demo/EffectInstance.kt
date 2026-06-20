package com.example.audio_video_framework_demo

/**
 * Effect Instance — a particular *use* of a built-in Effect Definition on the
 * timeline (CONTEXT.md / ADR-0012, issue 0019). [name] selects the definition
 * (one of [NativeEditor.availableEffects], e.g. "grayscale"); [paramKeys] /
 * [paramValues] override its declared defaults. Unspecified params keep the
 * definition's defaults — `EffectInstance("grayscale")` reproduces the
 * pre-0019 full-strength grayscale.
 *
 * The two arrays are PARALLEL: `paramKeys[i]` is the GLSL uniform name (e.g.
 * "u_intensity") and `paramValues[i]` is a 1/2/3/4-length [FloatArray] giving
 * the float / vec2 / vec3 / vec4 / color value. The flat shape (instead of
 * `Map<String, FloatArray>`) is a deliberate JNI choice: the native bridge
 * walks three primitive-typed Object fields per instance, no Java `Map`
 * traversal (ADR-0012).
 *
 * Most callers want the [NativeEditor.effectOf] builder, e.g.
 *
 *   editor.addClip(uri, effects = listOf(
 *       effectOf("grayscale", "u_intensity" to floatArrayOf(0.5f)),
 *       effectOf("invert"),
 *   ))
 */
data class EffectInstance(
    val name: String,
    val paramKeys: Array<String> = emptyArray(),
    val paramValues: Array<FloatArray> = emptyArray(),
) {
    init {
        require(paramKeys.size == paramValues.size) {
            "EffectInstance: paramKeys.size=${paramKeys.size} != " +
                "paramValues.size=${paramValues.size}"
        }
        for (v in paramValues) {
            require(v.size in 1..4) {
                "EffectInstance: param value must be 1..4 floats (got ${v.size})"
            }
        }
    }
}
