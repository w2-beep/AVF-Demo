package com.example.audio_video_framework_demo.studio.engine

import android.view.Surface
import com.example.audio_video_framework_demo.NativeEditor
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.EditProject
import com.example.audio_video_framework_demo.studio.model.TrackKind

/**
 * Wraps the add-only native [NativeEditor] and rebuilds it from an immutable
 * [EditProject] on each committed edit (ADR-0001): release the old editor, make
 * a new one, re-add every track/clip, prepare(), then seek back to the playhead.
 *
 * All editor-touching methods are synchronized; the ViewModel calls [rebuild]
 * off the main thread and transport (play/pause/seek) from the main thread.
 */
class TimelineEngine {

    interface Events {
        fun onFirstFrame() {}
        fun onError(code: Int, message: String) {}
        fun onEos() {}
        fun onExportProgress(progress: Double) {}
        fun onExportDone(success: Boolean, message: String) {}
    }

    var events: Events? = null

    private var editor: NativeEditor? = null
    private var surface: Surface? = null
    private var workDir: String? = null
    private var fontBytes: ByteArray? = null

    @Synchronized
    fun setSurface(s: Surface?) {
        surface = s
    }

    @Synchronized
    fun setWorkDir(dir: String) {
        workDir = dir
    }

    @Synchronized
    fun setFont(bytes: ByteArray?) {
        fontBytes = bytes
    }

    @get:Synchronized
    val hasSurface: Boolean get() = surface != null

    private val forwarding = object : NativeEditor.Listener {
        override fun onFirstFrameRendered() { events?.onFirstFrame() }
        override fun onError(code: Int, message: String) { events?.onError(code, message) }
        override fun onEos() { events?.onEos() }
        override fun onExportProgress(progress: Double) { events?.onExportProgress(progress) }
        override fun onExportDone(success: Boolean, message: String) { events?.onExportDone(success, message) }
    }

    /**
     * Tear down the current editor and build a fresh one from [project], landing
     * paused on [playheadUs] (timeline microseconds). Returns true on success.
     * Call off the main thread — prepare() reopens decoders and can take time.
     */
    @Synchronized
    fun rebuild(project: EditProject, playheadUs: Long): Boolean {
        editor?.release()
        editor = null

        val s = surface ?: return false
        if (project.isEmpty) return false

        val e = NativeEditor()
        e.setListener(forwarding)
        workDir?.let { e.setWorkDir(it) }
        if (!e.setPreviewSurface(s)) { e.release(); return false }
        fontBytes?.let { e.setDefaultFont(it) }
        e.setProjectFps(project.projectFps)

        // Add Video tracks first (lower z), then Text tracks (on top). Editor
        // auto-declares a Video track on first clip; text clips ride video tracks.
        val ordered = project.tracks.sortedBy { if (it.kind == TrackKind.Video) 0 else 1 }
        for (track in ordered) {
            for (clip in track.sortedClips) {
                if (!addClip(e, track.id, clip)) { e.release(); return false }
            }
        }

        if (!e.prepare()) { e.release(); return false }
        editor = e
        if (playheadUs > 0) e.seek(playheadUs / 1000L, interactive = false)
        return true
    }

    private fun addClip(e: NativeEditor, trackId: String, c: EditClip): Boolean = when {
        c.isText -> e.addTextClip(
            content = c.text!!,
            timelineStartUs = c.timelineStartUs,
            durationUs = c.stillDurationUs,
            trackId = trackId,
            size = c.textSizeFrac,
            fillRgba = c.textFillRgba,
            dstX = c.dstX, dstY = c.dstY, dstW = c.dstW, dstH = c.dstH,
            style = c.textStyle,
        )
        else -> e.addClip(
            sourceUri = c.sourceUri,
            sourceInUs = c.sourceInUs,
            sourceOutUs = if (c.isFreeze) -1L else c.effectiveSourceOutUs,
            timelineStartUs = c.timelineStartUs,
            trackId = trackId,
            gain = c.gain,
            opacity = c.opacity,
            effects = c.effects,
            dstX = c.dstX, dstY = c.dstY, dstW = c.dstW, dstH = c.dstH,
            speed = c.speed.toDouble(),
            pitchFollow = c.pitchFollow,
            freezeDurationUs = if (c.isFreeze) c.stillDurationUs else -1L,
            reversed = c.reversed,
        )
    }

    @Synchronized fun play(): Boolean = editor?.play() ?: false
    @Synchronized fun pause(): Boolean = editor?.pause() ?: false
    @Synchronized fun seekMs(ms: Long, interactive: Boolean): Boolean =
        editor?.seek(ms.coerceAtLeast(0L), interactive) ?: false
    @Synchronized fun step(frames: Int): Boolean = editor?.step(frames) ?: false

    fun positionMs(): Long = editor?.positionMs() ?: -1L
    fun durationMs(): Long = editor?.durationMs() ?: -1L
    val isPrepared: Boolean get() = editor != null

    @Synchronized
    fun startExport(
        outputUrl: String,
        width: Int,
        height: Int,
        fps: Int,
        codec: String = "h264",
    ): Boolean = editor?.startExport(outputUrl, codec, width, height, fps) ?: false

    @Synchronized
    fun release() {
        editor?.release()
        editor = null
    }
}
