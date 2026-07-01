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
    // The Filmstrip Surface (ADR-0044), stashed like [surface]: the filmstrip
    // SurfaceView's surfaceCreated can fire BEFORE any editor exists (it races the
    // preview SurfaceView, which is what triggers the first rebuild). We remember
    // the last handle here and (re)apply it after every [rebuild] prepare, since a
    // rebuild mints a fresh editor/Compositor/FilmstripRenderer. null = detached.
    private var filmSurface: Surface? = null
    // The exact Surface the live [editor] was bound to (in [rebuild] via
    // setPreviewSurface). A warm [reconcile] keeps the editor's EGL/surface, so
    // if the preview SurfaceView was destroyed + recreated (e.g. the media
    // picker Activity round-trip, or a preview resize) the host hands us a NEW
    // Surface object. Reconciling onto it would leave the editor rendering to
    // the dead Surface — a black preview while the compositor keeps producing
    // correct frames. Tracking it lets [reconcile] force a full [rebuild] (which
    // re-binds via setPreviewSurface) whenever the Surface identity changed.
    private var editorSurface: Surface? = null
    // Set when the preview Surface is destroyed under a live editor. Android
    // often RECYCLES the same Surface object across a destroy→recreate (e.g. the
    // media-picker Activity round-trip), so object identity alone can't detect
    // that the editor's EGLSurface went stale. This flag survives the recreate
    // and forces the next [reconcile] down the full [rebuild] path, which
    // re-binds a fresh EGLSurface via setPreviewSurface. Without it a warm
    // reconcile keeps rendering into the dead Surface — a black preview while
    // the compositor still produces correct frames.
    private var surfaceDirty = false
    private var workDir: String? = null
    private var fontBytes: ByteArray? = null

    @Synchronized
    fun setSurface(s: Surface?) {
        // A destroy (s == null) under a live editor invalidates its EGLSurface;
        // remember it so the next reconcile rebinds even if Android hands back
        // the same Surface object on recreate.
        if (s == null && editor != null) surfaceDirty = true
        surface = s
    }

    /**
     * Live-rebind a recreated preview [s] onto the live editor WITHOUT a rebuild
     * (app background→foreground / media-picker round-trip): the native GL sink
     * swaps its EGL window surface in place, keeping the Compositor / decoders /
     * timeline / playhead alive — no timeline reload, no black gap. Returns true
     * if a live editor absorbed the rebind; false when there is no editor yet
     * (cold start) or the native rebind failed, so the caller cold-[rebuild]s.
     */
    @Synchronized
    fun rebindSurface(s: Surface): Boolean {
        surface = s
        val e = editor ?: return false
        val ok = e.rebindPreviewSurface(s)
        if (ok) {
            editorSurface = s
            surfaceDirty = false
        }
        return ok
    }

    /**
     * The preview Surface was destroyed under a live editor (background / picker):
     * detach the native sink so its render thread stops drawing to the now-dead
     * window, while keeping the editor / decoders / timeline alive for the
     * imminent [rebindSurface]. A no-op when there is no live editor.
     */
    @Synchronized
    fun detachSurface() {
        surface = null
        val e = editor ?: return
        e.rebindPreviewSurface(null)
        surfaceDirty = true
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

        if (!addAll(e, project)) { e.release(); return false }

        if (!e.prepare()) { e.release(); return false }
        editor = e
        editorSurface = s
        surfaceDirty = false
        // (Re)bind the Filmstrip Surface onto the fresh editor (ADR-0044). Its
        // SurfaceView may have been created before this editor existed, so the
        // stashed handle is applied here rather than lost.
        filmSurface?.let { e.setFilmstripSurface(it) }
        if (playheadUs > 0) e.seek(playheadUs / 1000L, interactive = false)
        return true
    }

    /**
     * Timeline Reconcile (ADR-0002 demo): apply [project] to the live editor IN
     * PLACE — clear the authored timeline, re-add the whole desired clip set with
     * stable Clip Identities, then [NativeEditor.reconcile] (warm-rebuilds the
     * Compositor + Mixer on the worker, keeping surface / EGL / playhead). Far
     * cheaper than [rebuild]'s release + recreate. Falls back to a full [rebuild]
     * for a cold start (no editor yet), an empty timeline, or any native failure,
     * so the caller always lands in a correct state. Call off the main thread.
     */
    @Synchronized
    fun reconcile(project: EditProject, playheadUs: Long): Boolean {
        val e = editor ?: return rebuild(project, playheadUs)  // cold start
        // The warm path needs a non-empty timeline (native rejects an empty
        // reconcile); an empty project means the user deleted everything, which
        // the cold rebuild path handles (it returns false on an empty project).
        if (project.isEmpty) return rebuild(project, playheadUs)
        // Surface was destroyed+recreated under the live editor (picker round-trip
        // / resize). The normal recovery is a live [rebindSurface] (no rebuild),
        // which clears [surfaceDirty] and re-points [editorSurface]; this branch
        // is the SAFETY NET for when that rebind never happened or failed (a warm
        // reconcile would otherwise keep the editor bound to the dead EGLSurface →
        // black preview). Android may recycle the same Surface object, so trust
        // [surfaceDirty], not identity.
        if (surfaceDirty || surface !== editorSurface) return rebuild(project, playheadUs)

        if (!e.clearClips() || !addAll(e, project) || !e.reconcile(playheadUs)) {
            // Half-applied or unsupported edit — start clean from a full rebuild.
            return rebuild(project, playheadUs)
        }
        return true
    }

    // Add every track's clips in z-order (declaration order = z, bottom→top,
    // editor.cc:60): main Video below, then Overlay media (画中画), then Text on
    // top. The editor auto-declares a Video-role track on first clip id; overlay
    // and text clips ride their own such tracks (ADR-0006/0008).
    private fun addAll(e: NativeEditor, project: EditProject): Boolean {
        val ordered = project.tracks.sortedBy {
            when (it.kind) {
                TrackKind.Video -> 0
                TrackKind.Overlay -> 1
                TrackKind.Text -> 2
            }
        }
        for (track in ordered) {
            for (clip in track.sortedClips) {
                if (!addClip(e, track.id, clip)) return false
            }
        }
        return true
    }

    // Expand a clip's 剪映-style grouped Keyframes into the core's per-channel
    // Property Curves (demo ADR-0004 / avf ADR-0033). stageKeyframe() buffers
    // each anchor by channel for the NEXT add*; the native Holder drains them
    // into the clip's animated_properties. A clip with no Keyframes stages
    // nothing, so it stays byte-identical to its static fields. [atUs] is already
    // in the channel's anchor axis (source-time for media, clip-relative timeline
    // time for stills — see EditClip.keyframeAnchorAt), which is exactly what the
    // core expects per clip kind.
    private fun stageKeyframes(e: NativeEditor, c: EditClip) {
        if (c.keyframes.isEmpty()) return
        for (k in c.keyframes.sortedBy { it.atUs }) {
            e.stageKeyframe(NativeEditor.CHANNEL_SCALE, k.atUs, k.scale)
            e.stageKeyframe(NativeEditor.CHANNEL_TRANSLATE_X, k.atUs, k.translateX)
            e.stageKeyframe(NativeEditor.CHANNEL_TRANSLATE_Y, k.atUs, k.translateY)
            e.stageKeyframe(NativeEditor.CHANNEL_ROTATION, k.atUs, k.rotationDeg)
            e.stageKeyframe(NativeEditor.CHANNEL_OPACITY, k.atUs, k.opacity)
        }
    }

    private fun addClip(e: NativeEditor, trackId: String, c: EditClip): Boolean {
        stageKeyframes(e, c)
        // Per-glyph entrance animation (剪映 文字→动画, issue 0038): stage the
        // clip's TextAnim so the NEXT addTextClip consumes it into text_anim.
        // No-op for an empty anim (无) → the Text Pass static cache fast path.
        if (c.text != null) e.stageTextAnim(c.textAnim)
        return addClipInner(e, trackId, c)
    }

    private fun addClipInner(e: NativeEditor, trackId: String, c: EditClip): Boolean = when {
        // A Text Clip is identified by a non-null [text] — INCLUDING an empty
        // draft (text == "") pre-built when the text panel opens. `isText`
        // requires non-empty content (UI semantics), so routing on it here would
        // misclassify the empty draft as a video clip and hand native an
        // undecodable empty-source clip (VideoTrack::open → "no source set").
        c.text != null -> e.addTextClip(
            content = c.text,
            timelineStartUs = c.timelineStartUs,
            durationUs = c.stillDurationUs,
            trackId = trackId,
            size = c.textSizeFrac,
            // Fill colour is the single source of truth in TextStyle (ADR-0036
            // merge); fall back to opaque white if a clip somehow lacks a style.
            fillRgba = c.textStyle?.fillRgba ?: 0xFFFFFFFFL,
            dstX = c.dstX, dstY = c.dstY, dstW = c.dstW, dstH = c.dstH,
            style = c.textStyle,
            id = c.id,
            scale = c.scale,
            translateX = c.translateX,
            translateY = c.translateY,
            rotationDeg = c.rotationDeg,
        )
        c.isImage -> e.addImageClip(
            uri = c.imageUri!!,
            timelineStartUs = c.timelineStartUs,
            durationUs = c.stillDurationUs,
            trackId = trackId,
            opacity = c.opacity,
            effects = c.effects,
            dstX = c.dstX, dstY = c.dstY, dstW = c.dstW, dstH = c.dstH,
            id = c.id,
            scale = c.scale,
            translateX = c.translateX,
            translateY = c.translateY,
            rotationDeg = c.rotationDeg,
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
            id = c.id,
            scale = c.scale,
            translateX = c.translateX,
            translateY = c.translateY,
            rotationDeg = c.rotationDeg,
        )
    }

    /**
     * Live-set a clip's static Layout transform WITHOUT a rebuild/reconcile
     * (ADR-0003 demo: canvas direct manipulation). Returns false if the editor
     * isn't prepared or the clip isn't live (caller falls back to a commit).
     */
    @Synchronized
    fun setClipTransform(
        id: String,
        scale: Float,
        translateX: Float,
        translateY: Float,
        rotationDeg: Float,
    ): Boolean = editor?.setClipTransform(id, scale, translateX, translateY, rotationDeg) ?: false

    /**
     * Live-set a Text Clip's STYLE + dst rect WITHOUT a rebuild/reconcile (剪映
     * 实时调样式 热路径). The dst is re-pushed so size-affecting style (描边/阴影/
     * 发光 粗细) that grows the Text Pass texture doesn't shrink the 字号. Returns
     * false if the editor isn't prepared or the clip isn't a live Text Clip
     * (caller falls back to a warm reconcile).
     */
    @Synchronized
    fun setClipTextStyle(
        id: String,
        style: com.example.audio_video_framework_demo.TextStyle,
        dstX: Float,
        dstY: Float,
        dstW: Float,
        dstH: Float,
    ): Boolean = editor?.setClipTextStyle(id, style, dstX, dstY, dstW, dstH) ?: false

    /**
     * Measure a Text Clip's rendered picture size in px (ADR-0003 demo Phase 2):
     * the source dimensions the canvas selection box needs to hug the text.
     * Returns null if the editor isn't built or no font is registered.
     */
    @Synchronized
    fun measureText(
        content: String,
        sizeFrac: Float,
        canvasWidth: Int,
        canvasHeight: Int,
        style: com.example.audio_video_framework_demo.TextStyle? = null,
    ): Pair<Int, Int>? =
        editor?.measureText(content, sizeFrac, canvasWidth, canvasHeight, style)

    @Synchronized fun play(): Boolean = editor?.play() ?: false
    @Synchronized fun pause(): Boolean = editor?.pause() ?: false
    @Synchronized fun seekMs(ms: Long, interactive: Boolean): Boolean =
        editor?.seek(ms.coerceAtLeast(0L), interactive) ?: false
    @Synchronized fun step(frames: Int): Boolean = editor?.step(frames) ?: false

    /**
     * Report the timeline's currently VISIBLE range + zoom (ADR-0044) so the
     * engine fills each track's Filmstrip Cache at the matching Thumbnail Ladder
     * rung. Fill-only; the host debounces pan/zoom before calling this.
     */
    @Synchronized
    fun setFilmstripView(visibleLoMs: Long, visibleHiMs: Long, pxPerSec: Double): Boolean =
        editor?.setFilmstripView(
            visibleLoMs.coerceAtLeast(0L), visibleHiMs.coerceAtLeast(0L), pxPerSec,
        ) ?: false

    /**
     * Push the Filmstrip render center (playhead timeline-time, microseconds)
     * directly (ADR-0044) — un-debounced so the strip pixel-locks to the ruler
     * during a scrub without the seek-worker latency.
     */
    @Synchronized
    fun setFilmstripCenter(centerUs: Long): Boolean =
        editor?.setFilmstripCenter(centerUs.coerceAtLeast(0L)) ?: false

    /**
     * Attach / swap / detach the Filmstrip Surface (ADR-0044) — the engine's
     * second output window where timeline thumbnails are drawn. Pass null to
     * detach (Compose surface destroyed).
     */
    @Synchronized
    fun setFilmstripSurface(surface: Surface?): Boolean {
        // Stash so a pre-editor surfaceCreated (races the preview SurfaceView) is
        // (re)applied at the next rebuild; also forward live if an editor exists.
        filmSurface = surface
        return editor?.setFilmstripSurface(surface) ?: false
    }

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
        editorSurface = null
    }
}
