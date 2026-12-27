package com.example.audio_video_framework_demo.studio.model

import kotlin.math.max
import kotlin.math.min

object TimelineGrid {
    const val DEFAULT_FPS = 30
    const val MIN_FPS = 1
    const val MAX_FPS = 240
    const val TOLERANCE_NS = 1_000L

    fun frameDurationNs(fps: Int = DEFAULT_FPS): Long =
        1_000_000_000L / fps.coerceIn(MIN_FPS, MAX_FPS)

    fun floorFrameIndex(timeUs: Long, fps: Int = DEFAULT_FPS): Long {
        if (timeUs <= 0L) return 0L
        val fd = frameDurationNs(fps)
        val tol = min(TOLERANCE_NS, fd - 1L)
        val ns = max(0L, timeUs) * 1000L
        return (ns + tol) / fd
    }

    fun frameToUs(frameIndex: Long, fps: Int = DEFAULT_FPS): Long {
        val idx = max(0L, frameIndex)
        return (idx * frameDurationNs(fps)) / 1000L
    }

    fun snapUs(timeUs: Long, fps: Int = DEFAULT_FPS): Long =
        frameToUs(floorFrameIndex(timeUs, fps), fps)

    fun durationFrames(durationUs: Long, fps: Int = DEFAULT_FPS): Long {
        if (durationUs <= 0L) return 0L
        val fd = frameDurationNs(fps)
        val tol = min(TOLERANCE_NS, fd - 1L)
        val ns = durationUs * 1000L
        val frames = (ns + tol) / fd
        return max(1L, frames)
    }

    fun quantizeDurationUs(durationUs: Long, fps: Int = DEFAULT_FPS): Long {
        val frames = durationFrames(durationUs, fps)
        if (frames <= 0L) return 0L
        return frameToUs(frames, fps)
    }

    fun snapDeltaUs(deltaUs: Long, fps: Int = DEFAULT_FPS): Long {
        if (deltaUs == 0L) return 0L
        val fd = frameDurationNs(fps)
        val tol = min(TOLERANCE_NS, fd - 1L)
        return if (deltaUs > 0L) {
            val frames = (deltaUs * 1000L + tol) / fd
            (frames * fd) / 1000L
        } else {
            val frames = (-deltaUs * 1000L + tol) / fd
            -((frames * fd) / 1000L)
        }
    }
}