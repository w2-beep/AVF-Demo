package com.example.audio_video_framework_demo.shared

import com.example.audio_video_framework_demo.NativePlayer

/**
 * Host-side logging that flows into avf's Logger, so UI/Kotlin lines land in the
 * SAME sink as native logs — the file at /sdcard/AVF/avf-demo.log plus logcat.
 * Use this (not android.util.Log) when you want a unified "看日志". Levels map to
 * avf::LogLevel ordinals (0=Trace..4=Error). No-op safely if the native lib or
 * sink isn't ready.
 */
object AvfLog {
    fun trace(tag: String, msg: String) = emit(0, tag, msg)
    fun debug(tag: String, msg: String) = emit(1, tag, msg)
    fun info(tag: String, msg: String) = emit(2, tag, msg)
    fun warn(tag: String, msg: String) = emit(3, tag, msg)
    fun error(tag: String, msg: String) = emit(4, tag, msg)

    private fun emit(level: Int, tag: String, msg: String) {
        try {
            NativePlayer.nativeLog(level, tag, msg)
        } catch (_: Throwable) {
            // Native lib not loaded / sink not installed yet — drop silently.
        }
    }
}
