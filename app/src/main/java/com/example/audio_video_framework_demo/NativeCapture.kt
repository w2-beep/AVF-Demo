package com.example.audio_video_framework_demo

import android.content.res.AssetManager
import android.view.Surface

/**
 * Kotlin bridge for the native Capture path (ADR-0048).
 *
 * Slice 1: a live camera preview - the native side owns an [AndroidCameraSrc]
 * feeding a GL capture-render stage that draws each camera frame to the given
 * preview [Surface]. Effects, face landmarks, recording and streaming land in
 * later slices behind the same start/stop.
 *
 * Single live session at a time; [start] is a no-op while one is running.
 */
object NativeCapture {
    init { System.loadLibrary("audio_video_framework_demo") }

    const val CAMERA_BACK  = 0
    const val CAMERA_FRONT = 1

    private var handle: Long = 0L

    /** Start preview into [surface]. Returns false if camera/GL bring-up failed. */
    fun start(
        surface: Surface,
        assets: AssetManager,
        width: Int,
        height: Int,
        cameraId: Int,
    ): Boolean {
        if (handle != 0L) return true
        handle = nativeStart(surface, assets, width, height, cameraId)
        return handle != 0L
    }

    fun stop() {
        if (handle == 0L) return
        val h = handle
        handle = 0L
        nativeStop(h)
    }

    /** Set the live effect (a builtin_effects() name; empty clears to passthrough). */
    fun setEffect(name: String) {
        if (handle == 0L) return
        nativeSetEffect(handle, name)
    }

    /** Toggle the face Landmark Set debug overlay (contour lines + points). */
    fun setLandmarkOverlay(enabled: Boolean) {
        if (handle == 0L) return
        nativeSetLandmarkOverlay(handle, enabled)
    }

    /**
     * Set the Face Effect warp strength (slim/eye). 0 = off, 1 = default,
     * larger exaggerates. Cheap hot path - safe to call on every slider tick.
     */
    fun setEffectIntensity(strength: Float) {
        if (handle == 0L) return
        nativeSetEffectIntensity(handle, strength)
    }

    /** Actual capture resolution in use, e.g. "1920x1440"; empty if not running. */
    fun captureInfo(): String = if (handle == 0L) "" else nativeCaptureInfo(handle)

    fun isRunning(): Boolean = handle != 0L

    private external fun nativeStart(
        surface: Surface,
        assets: AssetManager,
        width: Int,
        height: Int,
        cameraId: Int,
    ): Long
    private external fun nativeSetEffect(handle: Long, name: String)
    private external fun nativeSetLandmarkOverlay(handle: Long, enabled: Boolean)
    private external fun nativeSetEffectIntensity(handle: Long, strength: Float)
    private external fun nativeCaptureInfo(handle: Long): String
    private external fun nativeStop(handle: Long)
}