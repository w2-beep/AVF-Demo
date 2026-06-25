package com.example.audio_video_framework_demo

/**
 * TextStyle — the 剪映-basic styling of a Text Clip (ADR-0036 / 0037, issue
 * 0036): outline (描边), shadow (阴影), background (背景), alignment and spacing.
 * Passed alongside [NativeEditor.addTextClip]; `null` there means plain fill.
 *
 * All MAGNITUDES are em-relative (a fraction of the type size) so they scale
 * with the text and stay resolution-independent (ADR-0037); the lone exception
 * is [wrapWidth], a fraction of the canvas WIDTH. Colours are 0xRRGGBBAA carried
 * as [Long] to preserve the top alpha bit. The native bridge reads these fields
 * via cached FieldIDs, mirroring [EffectInstance] (ADR-0012).
 */
data class TextStyle(
    val outlineWidth: Float = 0.0f,            // em fraction; 0 = no outline
    val outlineRgba: Long = 0x000000FFL,       // opaque black
    val shadowEnabled: Boolean = false,
    val shadowDx: Float = 0.0f,                // em fraction (right)
    val shadowDy: Float = 0.0f,                // em fraction (down)
    val shadowSoftness: Float = 0.0f,          // em fraction soft edge
    val shadowRgba: Long = 0x00000080L,        // 50% black
    val backgroundEnabled: Boolean = false,
    val backgroundRgba: Long = 0x000000FFL,    // opaque black
    val backgroundRadius: Float = 0.0f,        // em fraction
    val backgroundPadding: Float = 0.0f,       // em fraction
    val align: Int = ALIGN_LEFT,
    val letterSpacing: Float = 0.0f,           // em fraction
    val lineSpacing: Float = 1.0f,             // multiplier of natural line height
    val wrapWidth: Float = 0.0f,               // canvas-width fraction; 0 = no wrap
) {
    companion object {
        const val ALIGN_LEFT = 0
        const val ALIGN_CENTER = 1
        const val ALIGN_RIGHT = 2
    }
}
