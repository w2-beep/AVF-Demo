package com.example.audio_video_framework_demo

import android.content.Context
import android.view.Surface

/**
 * Thin Kotlin wrapper around the native avf::Player.
 *
 * Lifecycle:
 *   val p = NativePlayer(context)
 *   p.setListener(listener)        // optional but recommended
 *   p.setSurface(surfaceView.holder.surface)
 *   p.setUri("/sdcard/Movies/test.mp4")
 *   p.prepareAsync()
 *   // wait for Listener.onPrepared(true, ...)
 *   p.play()
 *   ...
 *   p.release()                    // MUST be called; frees native handle
 *
 * All Listener methods are invoked on avf's internal notify thread
 * (NOT the main thread); marshal to the UI thread yourself when needed.
 */
class NativePlayer(context: Context) {

    interface Listener {
        fun onPrepared(success: Boolean, message: String)
        fun onError(code: Int, message: String)
        fun onStateChanged(from: Int, to: Int)
        fun onEos()
        fun onSeekDone(success: Boolean, positionMs: Long)
        fun onSeekComplete()
        /**
         * Fires once per prepare() when the first decoded video frame has
         * been handed to SurfaceFlinger while the pipeline is still in
         * PAUSED. Use this to remove a poster / loading spinner: at the
         * moment this is called, the surface shows real content. Never
         * fires for audio-only sources.
         */
        fun onFirstFrameRendered() {}
    }

    /** Mirrors avf::Player::PrepareState (Idle/InProgress/Ready/Failed). */
    enum class PrepareState(val raw: Int) {
        Idle(0), InProgress(1), Ready(2), Failed(3), Unknown(-1);
        companion object {
            fun fromInt(v: Int): PrepareState =
                values().firstOrNull { it.raw == v } ?: Unknown
        }
    }

    private var handle: Long = nativeCreate(context.applicationContext)

    fun setListener(listener: Listener?) {
        check(handle != 0L) { "player already released" }
        nativeSetListener(handle, listener)
    }

    fun setSurface(surface: Surface?): Boolean {
        check(handle != 0L) { "player already released" }
        return nativeSetSurface(handle, surface)
    }

    fun setUri(uri: String): Boolean {
        check(handle != 0L) { "player already released" }
        return nativeSetUri(handle, uri)
    }

    fun setFd(fd: Int): Boolean {
        check(handle != 0L) { "player already released" }
        return nativeSetFd(handle, fd)
    }

    /**
     * Toggle seamless loop playback. May be called any time after [setUri] /
     * [setFd]; the next time playback reaches EOF the demuxer rearms an
     * internal seek-to-0 instead of emitting EOS.
     */
    fun setLoop(loop: Boolean): Boolean {
        check(handle != 0L) { "player already released" }
        return nativeSetLoop(handle, loop)
    }

    fun prepareAsync(): Boolean = nativePrepareAsync(handle)
    fun play():         Boolean = nativePlay(handle)
    fun pause():        Boolean = nativePause(handle)
    fun stop():         Boolean = nativeStop(handle)
    fun seek(positionMs: Long): Boolean = nativeSeek(handle, positionMs)

    /** Returns current playback position in ms, or -1 if unavailable. */
    fun positionMs(): Long = if (handle == 0L) -1 else nativePosition(handle)

    /** Returns total duration in ms, or -1 if unknown (live / unseekable). */
    fun durationMs(): Long = if (handle == 0L) -1 else nativeDuration(handle)

    fun prepareState(): PrepareState =
        if (handle == 0L) PrepareState.Unknown
        else PrepareState.fromInt(nativePrepareState(handle))

    /** Idempotent. After calling this the instance must not be used. */
    fun release() {
        if (handle != 0L) {
            nativeSetListener(handle, null)
            nativeDestroy(handle)
            handle = 0L
        }
    }

    // --- JNI ---------------------------------------------------------------
    private external fun nativeCreate(appContext: Context): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeSetListener(handle: Long, listener: Listener?)
    private external fun nativeSetSurface(handle: Long, surface: Surface?): Boolean
    private external fun nativeSetUri(handle: Long, uri: String): Boolean
    private external fun nativeSetFd(handle: Long, fd: Int): Boolean
    private external fun nativeSetLoop(handle: Long, loop: Boolean): Boolean
    private external fun nativePrepareAsync(handle: Long): Boolean
    private external fun nativePlay(handle: Long): Boolean
    private external fun nativePause(handle: Long): Boolean
    private external fun nativeStop(handle: Long): Boolean
    private external fun nativeSeek(handle: Long, positionMs: Long): Boolean
    private external fun nativePosition(handle: Long): Long
    private external fun nativeDuration(handle: Long): Long
    private external fun nativePrepareState(handle: Long): Int

    companion object {
        init { System.loadLibrary("audio_video_framework_demo") }

        /**
         * Install a rotating file sink for avf logs. Idempotent — the first
         * call wins, subsequent calls are no-ops.
         *
         * Caller is responsible for picking a writable path. On Android 11+
         * `/sdcard/<anywhere>` requires MANAGE_EXTERNAL_STORAGE; the
         * app-private external dir [Context.getExternalFilesDir] works with
         * no extra permission.
         *
         * The native side will mkdir -p the parent directory if it doesn't
         * exist. A failed probe is logged but doesn't throw — log records
         * just won't reach disk in that case (logcat is always available).
         */
        @JvmStatic
        fun installLogSink(absolutePath: String): Boolean =
            nativeInstallLogSink(absolutePath)

        @JvmStatic
        private external fun nativeInstallLogSink(absolutePath: String): Boolean

        /**
         * Route a host (Kotlin) log line into avf's Logger so it lands in the
         * same file/logcat sink as native logs (unified "看日志"). [level] is the
         * avf::LogLevel ordinal: 0=Trace, 1=Debug, 2=Info, 3=Warn, 4=Error.
         */
        @JvmStatic
        external fun nativeLog(level: Int, tag: String, message: String)
    }
}
