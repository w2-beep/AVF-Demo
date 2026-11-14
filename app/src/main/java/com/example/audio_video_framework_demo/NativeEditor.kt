package com.example.audio_video_framework_demo

import android.view.Surface

/**
 * Thin Kotlin wrapper around the native avf::Editor (P1 scope: single
 * clip preview with shader effects). Lifecycle mirrors [NativePlayer]:
 *
 *   val e = NativeEditor()
 *   e.setListener(listener)
 *   e.setPreviewSurface(surfaceView.holder.surface)
 *   e.addClip("/sdcard/Movies/test.mp4", listOf(EffectInstance("grayscale")))
 *   e.prepare()        // builds the graph, shows the first frame (paused)
 *   e.seek(1_000)      // frame-accurate while paused
 *   e.play()           // clock-paced; e.pause() to hold, e.step(±1) while paused
 *   ...
 *   e.release()
 *
 * Listener methods are invoked on avf's internal notify thread (NOT the
 * main thread); marshal to the UI thread yourself when needed.
 *
 * Effect names come from [availableEffects]; unknown names will cause
 * [prepare] to fail and trigger [Listener.onError] when the graph
 * walks to PAUSED. Use [effectOf] to build [EffectInstance]s with
 * per-instance param overrides:
 *
 *   effectOf("grayscale", "u_intensity" to floatArrayOf(0.5f))
 */
class NativeEditor {

    interface Listener {
        fun onError(code: Int, message: String) {}
        fun onEos() {}
        fun onFirstFrameRendered() {}

        /**
         * ADR-0044 (double-buffer anchor): a Filmstrip Band for [anchorUs] has been
         * presented onto its surface. Fires on a render thread; marshal to the UI
         * thread before touching Compose state. The host swaps a background-prepared
         * band in flash-free once the presented anchor matches the pending one.
         */
        fun onFilmstripAnchorPresented(anchorUs: Long) {}

        /**
         * Export progress in [0, 1], fired repeatedly on avf's notify thread
         * while [startExport] runs. Marshal to the UI thread before touching
         * views.
         */
        fun onExportProgress(progress: Double) {}

        /**
         * Export finished. [success] is false on failure or cancellation;
         * [message] is a human-readable status (e.g. "export complete" or the
         * failure reason). Fires once per [startExport], on the notify thread.
         */
        fun onExportDone(success: Boolean, message: String) {}

        /**
         * Reverse materialization progress in [0, 1] across all pending
         * reversed renditions (倒放, ADR-0031). Fired on the notify thread
         * while [materializeReversals] runs.
         */
        fun onReverseProgress(progress: Double) {}

        /**
         * Reverse materialization finished. [success] is false on failure or
         * cancellation; [message] is a status string. After success the
         * reversed renditions are cached and [prepare] will accept reversed
         * clips. Fires once per [materializeReversals], on the notify thread.
         */
        fun onReverseDone(success: Boolean, message: String) {}
    }

    private var handle: Long = nativeCreate()

    fun setListener(listener: Listener?) {
        check(handle != 0L) { "editor already released" }
        nativeSetListener(handle, listener)
    }

    fun setPreviewSurface(surface: Surface?): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeSetPreviewSurface(handle, surface)
    }

    /**
     * Live-rebind the preview surface WITHOUT a teardown/rebuild — call when the
     * preview SurfaceView's Surface is destroyed + recreated under a prepared
     * editor (app background→foreground, or a media-picker Activity round-trip).
     * The native GL sink swaps its EGL window surface in place, keeping the
     * Compositor / decoders / timeline / playhead alive, so the picture returns
     * with no black gap and no timeline reload. Pass `null` on the destroy
     * callback to detach (stop drawing to the dead window) and the new [surface]
     * on recreate. Before [prepare] it just records the window (== [setPreviewSurface]).
     */
    fun rebindPreviewSurface(surface: Surface?): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeRebindPreviewSurface(handle, surface)
    }

    fun addClip(sourceUri: String, effects: List<EffectInstance> = emptyList()): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeAddClip(handle, sourceUri, effects.toTypedArray())
    }

    /**
     * Add one clip with explicit trim + timeline placement (issue 0012
     * multi-clip). Times are microseconds. [sourceOutUs] < 0 means "to the end
     * of the source" (only valid for a single-clip timeline). Clips on one track
     * must not overlap; gaps render black video + silent audio.
     */
    fun addClip(
        sourceUri: String,
        sourceInUs: Long,
        sourceOutUs: Long,
        timelineStartUs: Long,
        effects: List<EffectInstance> = emptyList(),
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeAddClipEx(
            handle, sourceUri, effects.toTypedArray(),
            sourceInUs, sourceOutUs, timelineStartUs,
        )
    }

    /**
     * Full-descriptor add (issues 0013 / 0014 / 0024 — multi-track audio +
     * per-clip gain + per-clip video opacity + per-clip destination
     * rectangle). On top of [addClip(uri, in, out, ts)] this lets the caller
     * pin the clip to a named track, attenuate it in the audio mix, weight
     * it in the video over-blend, and place it at a sub-rect of the output:
     *
     *   - [trackId]: clips with the same id sequence on the same track and must
     *     not overlap; clips with DIFFERENT ids may overlap on the timeline and
     *     are summed (audio) / composited z-order (video — later track on top).
     *     An empty string is the implicit "track-0" — single-track callers can
     *     leave it.
     *   - [gain]: linear audio gain in the canonical domain. 1.0 = unity, 0.0 =
     *     mute. Values >1.0 are allowed but the mix is soft-limited downstream
     *     so amplifying past clipping costs headroom rather than wrapping.
     *   - [opacity]: video over-blend weight in [0, 1]. 1.0 = fully opaque
     *     (overwrites lower tracks), 0.0 = fully transparent (lower tracks
     *     show through). No-op on the audio side.
     *   - [dstX] / [dstY] / [dstW] / [dstH]: normalised destination rectangle
     *     in [0..1] with TOP-LEFT origin (issue 0024). Defaults are
     *     `{0, 0, 1, 1}` (full screen) so existing callers see no change.
     *     Top-right 30% PIP example: `dstX=0.65f, dstY=0.05f, dstW=0.30f,
     *     dstH=0.30f`. The picture is stretched into the rect (no aspect
     *     preservation in MVP). Ignored on the single-track preview path.
     *
     * Use this overload to test multi-track preview from the demo: give each
     * clip a distinct [trackId] and an [opacity] < 1.0 (or a corner [dstX/Y]
     * for proper PIP) on the upper track.
     */
    fun addClip(
        sourceUri: String,
        sourceInUs: Long,
        sourceOutUs: Long,
        timelineStartUs: Long,
        trackId: String,
        gain: Float,
        opacity: Float,
        effects: List<EffectInstance> = emptyList(),
        dstX: Float = 0.0f,
        dstY: Float = 0.0f,
        dstW: Float = 1.0f,
        dstH: Float = 1.0f,
        speed: Double = 1.0,
        pitchFollow: Boolean = false,
        // Freeze frame (定格, ADR-0032). > 0 makes this a Freeze clip: it holds
        // the frame at [sourceInUs] for this many microseconds; [sourceOutUs] /
        // [speed] are ignored. <= 0 (default) = an ordinary clip.
        freezeDurationUs: Long = -1,
        // Reverse (倒放, ADR-0031). true plays this clip's span backwards via a
        // reversed rendition; [materializeReversals] must run (and finish) before
        // [prepare]. Ignored for a Freeze clip.
        reversed: Boolean = false,
        // Clip Identity (CONTEXT "Clip Identity", ADR-0002 demo): host-assigned
        // stable id so a Timeline Reconcile can reuse this clip's open source
        // across edits. Empty (default) = the legacy anonymous add path.
        id: String = "",
        // Static Layout transform (剪映 基础变换, ADR-0034 / ADR-0003 demo):
        // canvas-manipulated scale (about the fitted-box centre), translate
        // (canvas-normalised fraction, right/down +) and rotation (clockwise °).
        // Identity (default) = no transform. Carried as scalars so the live
        // [setClipTransform] fast-path stays authoritative.
        scale: Float = 1.0f,
        translateX: Float = 0.0f,
        translateY: Float = 0.0f,
        rotationDeg: Float = 0.0f,
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeAddClipFull(
            handle, id, sourceUri, effects.toTypedArray(),
            sourceInUs, sourceOutUs, timelineStartUs,
            trackId, gain, opacity,
            dstX, dstY, dstW, dstH, speed, pitchFollow,
            freezeDurationUs, reversed,
            scale, translateX, translateY, rotationDeg,
        )
    }

    /**
     * Live-set one clip's static Layout transform by Clip Identity WITHOUT a
     * reconcile/rebuild (ADR-0003 demo: canvas direct manipulation). Stream this
     * per gesture-move so the clip tracks the finger; persist the final value
     * into the host timeline on gesture end (no rebuild needed — it is already
     * live). [scale] is the multiplier about the fitted-box centre, [translateX]
     * / [translateY] canvas-normalised fractions (right/down +), [rotationDeg]
     * clockwise. Returns false if not prepared or no live clip carries [id].
     */
    fun setClipTransform(
        id: String,
        scale: Float,
        translateX: Float,
        translateY: Float,
        rotationDeg: Float,
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeSetClipTransform(handle, id, scale, translateX, translateY, rotationDeg)
    }

    /**
     * Live-set one Text Clip's STYLE by Clip Identity WITHOUT a reconcile/rebuild
     * (剪映 实时调样式 热路径; sibling of [setClipTransform]). Stream this per
     * slider-move so the look tracks the finger; the engine re-rasterises just
     * that one Text Pass texture (cache miss on content+style) and re-composites.
     * Keeps the clip's content / size / font — only STYLE fields are overwritten.
     * The host reconciles only on commit (to settle dst for size-affecting fields
     * and collapse one undo). Returns false if not prepared or no live Text Clip
     * carries [id] (caller falls back to a warm reconcile).
     */
    fun setClipTextStyle(
        id: String,
        style: TextStyle,
        dstX: Float,
        dstY: Float,
        dstW: Float,
        dstH: Float,
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeSetClipTextStyle(handle, id, style.fillRgba, style, dstX, dstY, dstW, dstH)
    }

    /**
     * Register the default font used to rasterize Text Clips (ADR-0036). [bytes]
     * is a TTF/OTF read into memory (e.g. from an APK asset). Call before
     * [prepare] if the timeline has any Text Clip.
     */
    fun setDefaultFont(bytes: ByteArray): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeSetDefaultFont(handle, bytes)
    }

    /**
     * The rendered pixel size of a Text Clip's picture (ADR-0003 demo Phase 2):
     * the ink-expanded Text Pass output texture for [content] + [style] at [size]
     * (canvas-height fraction) on a [canvasWidth]×[canvasHeight] canvas. The host
     * uses it to size the canvas selection box so it hugs the text. Returns the
     * (width, height) in px, or null if no font is registered / the layout is
     * empty. Requires a font set via [setDefaultFont].
     */
    fun measureText(
        content: String,
        size: Float,
        canvasWidth: Int,
        canvasHeight: Int,
        style: TextStyle? = null,
    ): Pair<Int, Int>? {
        check(handle != 0L) { "editor already released" }
        val packed = nativeMeasureText(handle, content, size, style, canvasWidth, canvasHeight)
        if (packed < 0L) return null
        val w = (packed ushr 32).toInt()
        val h = (packed and 0xFFFFFFFFL).toInt()
        if (w <= 0 || h <= 0) return null
        return w to h
    }

    /**
     * Add a Text Clip (ADR-0036): a silent still clip whose picture is rasterized
     * styled text (a Text Pass), occupying [durationUs] on the video track named
     * [trackId]. No source media. [content] is UTF-8; [size] is the type size as
     * a fraction of the canvas HEIGHT; [fillRgba] is 0xRRGGBBAA. The text box is
     * placed by [dstX]/[dstY]/[dstW]/[dstH] ({0,0,1,1} = fill the canvas).
     * Register a font via [setDefaultFont] first.
     */
    @Suppress("LongParameterList")
    fun addTextClip(
        content: String,
        timelineStartUs: Long,
        durationUs: Long,
        trackId: String = "text-0",
        size: Float = 0.08f,
        fillRgba: Long = 0xFFFFFFFFL,
        dstX: Float = 0.0f,
        dstY: Float = 0.0f,
        dstW: Float = 1.0f,
        dstH: Float = 1.0f,
        style: TextStyle? = null,
        // Clip Identity (CONTEXT "Clip Identity", ADR-0002 demo): see [addClip].
        id: String = "",
        // Static Layout transform (剪映 基础变换, ADR-0003 demo Phase 2): persisted
        // so a canvas-manipulated Text Clip keeps its transform across rebuild.
        scale: Float = 1.0f,
        translateX: Float = 0.0f,
        translateY: Float = 0.0f,
        rotationDeg: Float = 0.0f,
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeAddTextClip(
            handle, id, content, trackId, timelineStartUs, durationUs,
            size, fillRgba, dstX, dstY, dstW, dstH, style,
            scale, translateX, translateY, rotationDeg,
        )
    }

    /**
     * Add an Image Clip (CONTEXT "Image Clip"): a still clip whose picture is a
     * decoded image FILE (the still-clip twin of a Text Clip). It carries no
     * media source — [uri] is the image path the native Image Pass decodes —
     * and holds that one picture for [durationUs]. Layout transform scalars are
     * persisted so a canvas-manipulated Image Clip survives rebuild/reconcile,
     * exactly like [addTextClip].
     */
    @Suppress("LongParameterList")
    fun addImageClip(
        uri: String,
        timelineStartUs: Long,
        durationUs: Long,
        trackId: String,
        opacity: Float = 1.0f,
        effects: List<EffectInstance> = emptyList(),
        dstX: Float = 0.0f,
        dstY: Float = 0.0f,
        dstW: Float = 1.0f,
        dstH: Float = 1.0f,
        id: String = "",
        scale: Float = 1.0f,
        translateX: Float = 0.0f,
        translateY: Float = 0.0f,
        rotationDeg: Float = 0.0f,
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeAddImageClip(
            handle, id, uri, trackId, timelineStartUs, durationUs,
            opacity, effects.toTypedArray(), dstX, dstY, dstW, dstH,
            scale, translateX, translateY, rotationDeg,
        )
    }

    /**
     * Add a time-ranged Effect Track span (issues 0017 / 0018 / 0019). While
     * the playhead is inside `[startMs, endMs)` the [effect] re-processes
     * either the WHOLE composited frame (Scope = global) or ONE specific
     * track's picture before it is composited (Scope = track:<id>); outside
     * the range it is a pass-through.
     *
     * - [trackId] names the OWNING effect track (auto-declared if absent).
     *   Multiple spans on the same id stack on one effect track.
     * - [targetTrackId] selects the [Scope][com.example.audio_video_framework_demo]
     *   (ADR-0010, the 作用对象 axis):
     *   - `""` (default) → `global`: re-process the final composite.
     *   - non-empty       → `track:<id>`: re-process only that media track,
     *     pre-composite. Must reference an already-declared media track
     *     (validation is enforced; an unknown id makes the call return false).
     *
     * Use [effectOf] for per-instance param overrides, e.g.:
     *
     *   addEffectSpan(
     *       effectOf("grayscale", "u_intensity" to floatArrayOf(0.5f)),
     *       startMs = 0, endMs = 1000, targetTrackId = "pip",
     *   )
     */
    fun addEffectSpan(
        effect: EffectInstance,
        startMs: Long,
        endMs: Long,
        trackId: String = "fx-0",
        targetTrackId: String = "",
        spanId: String = "",
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeAddEffectSpan(
            handle, trackId, effect, startMs, endMs, targetTrackId, spanId,
        )
    }

    /**
     * Hot 强度 setter for the Effect Segment [spanId] (avf ADR-0046): overwrite
     * one GLSL param [key] (e.g. "u_intensity") with [value] (1..4 floats) LIVE —
     * no reconcile/rebuild, the next composited frame reflects it (the
     * setClipTransform hot-path). Drive it from a slider under the
     * latency-and-hot-update rule: stream on drag (no undo), and let the host
     * model fold one undo on release. Returns false if no span with that id.
     */
    fun setEffectSpanParam(spanId: String, key: String, value: FloatArray): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeSetEffectSpanParam(handle, spanId, key, value)
    }

    /**
     * Add a boundary Transition (ADR-0029, 剪映-style) between two ADJACENT
     * clips on ONE track. The window of [durationMs] straddles their shared
     * boundary (D/2 on each side) and does NOT ripple — the total timeline
     * length is unchanged. In the lead-in half the outgoing clip plays while
     * the incoming clip's first frame is frozen; in the lag half the incoming
     * clip plays while the outgoing clip's last frame is frozen. Audio is a
     * hard cut at the boundary (no crossfade).
     *
     * - [trackId]: the track the two clips share (empty = implicit "track-0").
     * - [afterClipIndex]: the OUTGOING clip's index within that track's clips
     *   ordered by timeline_start; the transition sits between it and the next
     *   clip (so you need at least two abutting clips on that track).
     * - [durationMs]: the window width D (> 0). Clamped/validated at prepare.
     * - [name]: the Transition Definition name (one of [availableTransitions]),
     *   e.g. "dissolve", "wipe-right" (ADR-0030).
     *
     * Call before [prepare]. The clips-must-abut / window-must-fit validation
     * runs at [prepare] / [startExport], so an impossible pairing returns true
     * here but makes [prepare] fail with the reason (surfaced via onError).
     */
    fun addTransition(
        trackId: String,
        afterClipIndex: Int,
        durationMs: Long,
        name: String = "dissolve",
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeAddTransition(handle, trackId, afterClipIndex, name, durationMs)
    }

    /**
     * Live-set one Boundary Transition's window width by identity WITHOUT a
     * reconcile/rebuild (剪映 转场时长 热路径; sibling of [setClipTransform]). Stream
     * this per slider-move so the transition tracks the finger — the engine
     * mutates just that transition's duration on the running Compositor and
     * re-composites (no decoder touch, no re-prewarm). [trackId] + [afterClipIndex]
     * identify the boundary exactly as [addTransition]. The host reconciles only
     * on commit (to collapse one undo). Returns false if not prepared or no live
     * transition matches (caller falls back to a warm reconcile).
     */
    fun setTransitionDuration(
        trackId: String,
        afterClipIndex: Int,
        durationMs: Long,
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeSetTransitionDuration(handle, trackId, afterClipIndex, durationMs)
    }

    // --- Unified timeline API (ADR-0004) ----------------------------------
    // prepare() builds the lean preview graph + timeline worker and presents
    // the first frame at the clip's start (paused). seek() drives that worker
    // to any position — frame-accurate while paused, auto-resuming while
    // playing. play()/pause() are clock-paced play and instant-resume pause.
    // step(±n) frame-steps while paused (paused-only; fails while playing).
    fun prepare(): Boolean = nativePrepare(handle)
    // interactive=true: proxy-immediate, smooth for continuous dragging.
    // interactive=false: committed landing (tap / drag release) — briefly waits
    // for the exact frame so the picture doesn't jump on settle (ADR-0013).
    fun seek(positionMs: Long, interactive: Boolean = true): Boolean =
        nativeSeek(handle, positionMs, interactive)
    fun play():  Boolean = nativePlay(handle)
    fun pause(): Boolean = nativePause(handle)
    fun step(frames: Int): Boolean = nativeStep(handle, frames)

    // --- Timeline Reconcile (ADR-0002 demo) -------------------------------
    // Apply an edit to an already-[prepare]d editor IN PLACE, keeping the
    // surface / worker / EGL / playhead, instead of releasing + recreating the
    // whole editor. Declarative: clearClips(), re-add the WHOLE desired clip set
    // with stable Clip Identities (the `id` arg on [addClip]/[addTextClip]),
    // then reconcile(). reconcile() lands paused on the prior playhead and
    // returns false on a malformed timeline (the host then falls back to a full
    // rebuild). Both no-op (false) on a released handle.

    /** Drop the authored timeline (clips/tracks/spans/transitions); preview keeps running until [reconcile]. */
    fun clearClips(): Boolean = handle != 0L && nativeClearClips(handle)

    /**
     * Warm-apply the current clip set to the prepared editor in place (ADR-0002
     * demo), landing paused on [playheadUs] — the host's authoritative cursor.
     * Pass a negative value to let the engine keep its own last-applied position.
     */
    fun reconcile(playheadUs: Long = -1L): Boolean =
        handle != 0L && nativeReconcile(handle, if (playheadUs < 0) -1L else playheadUs / 1000L)

    /** Composition rate (project fps) for preview playback (ADR-0011); default 30. */
    fun setProjectFps(fps: Int): Boolean = nativeSetProjectFps(handle, fps)

    /**
     * Set the Project Resolution — the composition canvas size (画布比例, ADR-0016).
     * Both Preview and Export composite at it; Layouts are normalized against it.
     * On a PREPARED editor this pushes live into the Compositor (rebuilds only the
     * FBO), so a Canvas Ratio change reshapes the canvas without reopening decoders.
     * Pass ≤0 for either dim to fall back to the engine default (720×1280).
     */
    fun setProjectResolution(width: Int, height: Int): Boolean =
        handle != 0L && nativeSetProjectResolution(handle, width, height)

    /** Current clip duration in ms, or -1 if not prepared. */
    fun durationMs(): Long = nativeDurationMs(handle)

    /**
     * Current playhead in ms, or -1 before the first frame lands. Cheap;
     * UI is expected to poll this on a ~200ms tick to drive a progress
     * bar. Safe to call from the main thread.
     */
    fun positionMs(): Long = nativePositionMs(handle)

    /**
     * Total resident proxies summed across all tracks (debug / fill progress).
     * The fill itself runs entirely in the C++ core (ADR-0014/0015) and is
     * gated by play/pause; the demo only reads this count.
     */
    fun scrubProxyCount(): Long {
        if (handle == 0L) return 0L
        return nativeScrubProxyCount(handle)
    }

    /**
     * Report the timeline's currently VISIBLE range + zoom (ADR-0044) so the
     * engine fills each track's Filmstrip Cache at the matching Thumbnail Ladder
     * rung. Fill-only; presenting thumbnails is a separate surface call. An empty
     * range (hi <= lo) or pxPerSec <= 0 disables Filmstrip fill. High-frequency —
     * the caller should debounce pan/zoom.
     */
    fun setFilmstripView(visibleLoMs: Long, visibleHiMs: Long, pxPerSec: Double): Boolean {
        if (handle == 0L) return false
        return nativeSetFilmstripView(handle, visibleLoMs, visibleHiMs, pxPerSec)
    }

    /**
     * ADR-0044 (double-buffer anchor): set the Filmstrip Anchor (playhead
     * timeline-time, microseconds) for double-buffer target [k] (0/1) — the engine
     * tiles renderer [k]'s band around it and reports onFilmstripAnchorPresented
     * after the swap. The host renders the next anchor into the SPARE surface,
     * then reveals it flash-free.
     */
    fun setFilmstripAnchor(k: Int, centerUs: Long): Boolean {
        if (handle == 0L) return false
        return nativeSetFilmstripAnchor(handle, k, centerUs)
    }

    /**
     * ADR-0044 addendum (Overlay Filmstrip Band): declare the overlay-lane rows the
     * single Overlay band (k=2,3) tiles into. Parallel arrays — [trackIds][i] gets
     * the row [ys[i], ys[i]+hs[i]) in Overlay-Surface pixels. One band covers all
     * overlay lanes, so this never changes the surface count. The host re-pushes on
     * vertical scroll or lane add/remove.
     */
    fun setFilmstripOverlayLayout(
        trackIds: Array<String>, ys: FloatArray, hs: FloatArray
    ): Boolean {
        if (handle == 0L) return false
        return nativeSetFilmstripOverlayLayout(handle, trackIds, ys, hs)
    }

    /**
     * ADR-0044 addendum (剪映 跟手): push a live, uncommitted trim PREVIEW for [clipId]
     * while the user drags a trim handle so the Filmstrip band FOLLOWS the finger —
     * shrinking hides trimmed thumbnails, extending reveals the newly-exposed source.
     * Pass the clip's live placement in microseconds; [sourceOutUs] / [stillDurationUs]
     * < 0 mean "none" (a normal clip has no still_duration, a Freeze/Image ignores
     * source_out). [active] = false clears the preview; the commit that ends the drag
     * reconciles and clears it automatically, so there is no flash.
     */
    fun setFilmstripTrim(
        clipId: String, active: Boolean, startUs: Long, sourceInUs: Long,
        sourceOutUs: Long, stillDurationUs: Long, speed: Double
    ): Boolean {
        if (handle == 0L) return false
        return nativeSetFilmstripTrim(
            handle, clipId, active, startUs, sourceInUs, sourceOutUs,
            stillDurationUs, speed
        )
    }

    /**
     * Attach / swap / detach Filmstrip Surface [k] (ADR-0044 double-buffer) — one of
     * TWO output windows beside the preview SurfaceView, where the engine renders
     * tiled timeline thumbnails. Pass null to detach (Compose surface destroyed); a
     * new Surface attaches or swaps in place on the render thread. Safe before or
     * after [prepare]; a pre-prepare surface is adopted when the timeline builds.
     */
    fun setFilmstripSurface(k: Int, surface: Surface?): Boolean {
        if (handle == 0L) return false
        return nativeSetFilmstripSurface(handle, k, surface)
    }

    /**
     * Start a modal, video-only export (ADR-0009). Requires at least one clip
     * added (via [addClip]); a live preview timeline is torn down internally,
     * so the preview is gone once export starts — re-[prepare] to preview
     * again. Returns false if the export couldn't start (no clips, already
     * running, empty url); otherwise progress / completion arrive via
     * [Listener.onExportProgress] / [Listener.onExportDone].
     *
     * The config is honoured exactly (true frame-rate / resolution conversion):
     * the timeline is resampled onto [fps] and blitted at [width]x[height].
     * [codec] is "h264" (default) or "hevc"/"h265".
     */
    fun startExport(
        outputUrl: String,
        codec: String = "h264",
        width: Int = 720,
        height: Int = 1280,
        fps: Int = 30,
        videoBitrateBps: Int = 8_000_000,
    ): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeStartExport(handle, outputUrl, codec, width, height, fps, videoBitrateBps)
    }

    /**
     * Where the engine writes reversed renditions (倒放, ADR-0031). Pass a
     * writable, host-owned dir (e.g. `context.cacheDir.absolutePath`). Set
     * before [materializeReversals] / [prepare] when any clip is reversed.
     */
    fun setWorkDir(dir: String): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeSetWorkDir(handle, dir)
    }

    /**
     * Produce a reversed rendition for every reversed clip that lacks one
     * (async). Progress / completion arrive via [Listener.onReverseProgress] /
     * [Listener.onReverseDone]; call [prepare] only AFTER onReverseDone(true).
     * Returns false if it couldn't start (no work dir / already running).
     */
    fun materializeReversals(): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeMaterializeReversals(handle)
    }

    /** Idempotent. After calling this the instance must not be used. */
    fun release() {
        if (handle != 0L) {
            nativeSetListener(handle, null)
            nativeSetPreviewSurface(handle, null)
            nativeDestroy(handle)
            handle = 0L
        }
    }

    /**
     * Stage one Keyframe (ADR-0033) for the NEXT [addClip]. Call zero or more
     * times before adding the clip; the staged Keyframes are consumed into that
     * clip's animated Property Curve(s) and then cleared. [channel] is one of
     * [CHANNEL_OPACITY] / [CHANNEL_GAIN] / [CHANNEL_SCALE] / [CHANNEL_TRANSLATE_X]
     * / [CHANNEL_TRANSLATE_Y] / [CHANNEL_ROTATION]; [sourceTimeUs] is the
     * Keyframe's source-time; [value] the property value there. Linear interp.
     */
    fun stageKeyframe(channel: Int, sourceTimeUs: Long, value: Float): Boolean {
        check(handle != 0L) { "editor already released" }
        return nativeStageKeyframe(handle, channel, sourceTimeUs, value)
    }

    /**
     * Stage a [TextAnim] for the NEXT [addTextClip] (issue 0038). Pushes each
     * channel's keyframes plus the stagger_step into the disjoint TextAnim
     * staging on the native Holder; [addTextClip] consumes and clears it.
     * Empty [anim] is a no-op (caller can skip; the Text Pass then walks its
     * ADR-0036 §8 cache fast path).
     */
    fun stageTextAnim(anim: TextAnim) {
        check(handle != 0L) { "editor already released" }
        if (anim.isEmpty()) return
        fun push(ch: Int, keys: List<Pair<Long, Float>>) {
            for ((t, v) in keys) nativeStageTextAnimKeyframe(handle, ch, t, v)
        }
        push(TextAnim.CHANNEL_OPACITY,     anim.opacityKeys)
        push(TextAnim.CHANNEL_SCALE,       anim.scaleKeys)
        push(TextAnim.CHANNEL_TRANSLATE_X, anim.translateXKeys)
        push(TextAnim.CHANNEL_TRANSLATE_Y, anim.translateYKeys)
        push(TextAnim.CHANNEL_ROTATION,    anim.rotationKeys)
        if (anim.staggerStepUs != 0L) {
            nativeStageTextAnimStaggerStep(handle, anim.staggerStepUs)
        }
    }

    // --- JNI ---------------------------------------------------------------
    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeSetListener(handle: Long, listener: Listener?)
    private external fun nativeSetPreviewSurface(handle: Long, surface: Surface?): Boolean
    private external fun nativeRebindPreviewSurface(handle: Long, surface: Surface?): Boolean
    private external fun nativeSetFilmstripSurface(handle: Long, k: Int, surface: Surface?): Boolean
    private external fun nativeAddClip(
        handle: Long, sourceUri: String, effects: Array<EffectInstance>,
    ): Boolean
    private external fun nativeAddClipEx(
        handle: Long, sourceUri: String, effects: Array<EffectInstance>,
        sourceInUs: Long, sourceOutUs: Long, timelineStartUs: Long,
    ): Boolean
    @Suppress("LongParameterList")
    private external fun nativeAddClipFull(
        handle: Long, id: String, sourceUri: String, effects: Array<EffectInstance>,
        sourceInUs: Long, sourceOutUs: Long, timelineStartUs: Long,
        trackId: String, gain: Float, opacity: Float,
        dstX: Float, dstY: Float, dstW: Float, dstH: Float,
        speed: Double, pitchFollow: Boolean,
        freezeDurationUs: Long, reversed: Boolean,
        scale: Float, translateX: Float, translateY: Float, rotationDeg: Float,
    ): Boolean
    private external fun nativeSetClipTransform(
        handle: Long, id: String,
        scale: Float, translateX: Float, translateY: Float, rotationDeg: Float,
    ): Boolean
    private external fun nativeSetClipTextStyle(
        handle: Long, id: String, fillRgba: Long, style: TextStyle?,
        dstX: Float, dstY: Float, dstW: Float, dstH: Float,
    ): Boolean
    private external fun nativeSetDefaultFont(handle: Long, bytes: ByteArray): Boolean
    private external fun nativeMeasureText(
        handle: Long, content: String, size: Float, style: TextStyle?,
        canvasWidth: Int, canvasHeight: Int,
    ): Long
    @Suppress("LongParameterList")
    private external fun nativeAddImageClip(
        handle: Long, id: String, uri: String, trackId: String,
        timelineStartUs: Long, durationUs: Long,
        opacity: Float, effects: Array<EffectInstance>,
        dstX: Float, dstY: Float, dstW: Float, dstH: Float,
        scale: Float, translateX: Float, translateY: Float, rotationDeg: Float,
    ): Boolean
    @Suppress("LongParameterList")
    private external fun nativeAddTextClip(
        handle: Long, id: String, content: String, trackId: String,
        timelineStartUs: Long, durationUs: Long,
        size: Float, fillRgba: Long,
        dstX: Float, dstY: Float, dstW: Float, dstH: Float,
        style: TextStyle?,
        scale: Float, translateX: Float, translateY: Float, rotationDeg: Float,
    ): Boolean
    private external fun nativeAddEffectSpan(
        handle: Long, trackId: String, effect: EffectInstance,
        startMs: Long, endMs: Long, targetTrackId: String, spanId: String,
    ): Boolean
    private external fun nativeSetEffectSpanParam(
        handle: Long, spanId: String, key: String, value: FloatArray,
    ): Boolean
    private external fun nativeSetTransitionDuration(
        handle: Long, trackId: String, afterClipIndex: Int, durationMs: Long,
    ): Boolean
    private external fun nativeAddTransition(
        handle: Long, trackId: String, afterClipIndex: Int,
        name: String, durationMs: Long,
    ): Boolean
    private external fun nativePrepare(handle: Long): Boolean
    private external fun nativeSeek(
        handle: Long, positionMs: Long, interactive: Boolean,
    ): Boolean
    private external fun nativePlay(handle: Long): Boolean
    private external fun nativePause(handle: Long): Boolean
    private external fun nativeStep(handle: Long, frames: Int): Boolean
    private external fun nativeClearClips(handle: Long): Boolean
    private external fun nativeReconcile(handle: Long, playheadMs: Long): Boolean
    private external fun nativeSetProjectFps(handle: Long, fps: Int): Boolean
    private external fun nativeSetProjectResolution(handle: Long, width: Int, height: Int): Boolean
    private external fun nativeDurationMs(handle: Long): Long
    private external fun nativePositionMs(handle: Long): Long
    private external fun nativeScrubProxyCount(handle: Long): Long
    private external fun nativeSetFilmstripView(
        handle: Long, visibleLoMs: Long, visibleHiMs: Long, pxPerSec: Double,
    ): Boolean
    private external fun nativeSetFilmstripAnchor(handle: Long, k: Int, centerUs: Long): Boolean
    private external fun nativeSetFilmstripOverlayLayout(
        handle: Long, trackIds: Array<String>, ys: FloatArray, hs: FloatArray
    ): Boolean
    private external fun nativeSetFilmstripTrim(
        handle: Long, clipId: String, active: Boolean, startUs: Long,
        sourceInUs: Long, sourceOutUs: Long, stillDurationUs: Long, speed: Double,
    ): Boolean
    private external fun nativeStartExport(
        handle: Long, outputUrl: String, codec: String,
        width: Int, height: Int, fps: Int, videoBitrateBps: Int,
    ): Boolean
    private external fun nativeSetWorkDir(handle: Long, dir: String): Boolean
    private external fun nativeMaterializeReversals(handle: Long): Boolean
    private external fun nativeStageKeyframe(
        handle: Long, channel: Int, sourceTimeUs: Long, value: Float,
    ): Boolean
    private external fun nativeStageTextAnimKeyframe(
        handle: Long, channel: Int, sourceTimeUs: Long, value: Float,
    ): Boolean
    private external fun nativeStageTextAnimStaggerStep(
        handle: Long, stepUs: Long,
    ): Boolean

    companion object {
        init { System.loadLibrary("audio_video_framework_demo") }

        // Animatable channels (ADR-0033/0034), matching avf::AnimChannel ordinals.
        const val CHANNEL_OPACITY = 0
        const val CHANNEL_GAIN = 1
        const val CHANNEL_SCALE = 2
        const val CHANNEL_TRANSLATE_X = 3
        const val CHANNEL_TRANSLATE_Y = 4
        const val CHANNEL_ROTATION = 5

        /** Names suitable for [EffectInstance.name] (e.g. "grayscale", "invert"). */
        @JvmStatic
        fun availableEffects(): Array<String> = nativeAvailableEffects()

        /**
         * Transition Definition names suitable for [addTransition] (ADR-0030),
         * e.g. "dissolve", "fade", "wipe-right". Sourced from the C++ catalogue
         * (builtin_transitions), so the picker stays in sync with no hardcoded
         * list to renumber.
         */
        @JvmStatic
        fun availableTransitions(): Array<String> = nativeAvailableTransitions()

        /**
         * Convenience builder (issue 0019 / ADR-0012). Assembles the parallel
         * `paramKeys` / `paramValues` arrays so callers don't have to:
         *
         *   effectOf("grayscale")                                  // no params
         *   effectOf("grayscale", "u_intensity" to floatArrayOf(0.5f))
         */
        @JvmStatic
        fun effectOf(name: String, vararg params: Pair<String, FloatArray>): EffectInstance {
            if (params.isEmpty()) return EffectInstance(name)
            val keys = Array(params.size) { params[it].first }
            val vals = Array(params.size) { params[it].second }
            return EffectInstance(name, keys, vals)
        }

        @JvmStatic
        private external fun nativeAvailableEffects(): Array<String>

        @JvmStatic
        private external fun nativeAvailableTransitions(): Array<String>

        @JvmStatic
        private external fun nativeFaceDetectSmokeTest(model: ByteArray): String

        @JvmStatic
        private external fun nativeFaceDetectOnRgb(
            model: ByteArray, rgb: FloatArray, side: Int,
        ): String

        @JvmStatic
        private external fun nativeFaceDetectViaTexture(
            model: ByteArray, rgb: FloatArray, side: Int,
        ): String
        
        /**
        * Face-landmark bring-up smoke test (ADR-0049). [model] is the raw
        * `face_landmark.tflite` bytes (e.g. from an APK asset). Builds the
        * LiteRT GPU detector and runs a few inferences on a synthetic frame;
        * returns a human-readable summary (input size + cold/warm latency).
        * Watch logcat tag "AVF-Face" for LiteRT init/backend details.
        */
        @JvmStatic
        fun faceDetectSmokeTest(model: ByteArray): String =
            nativeFaceDetectSmokeTest(model)

        /**
        * Real-image bring-up check (ADR-0049): [rgb] is a pre-cropped face image,
        * [side]x[side]x3 floats in [0,1] (row-major NHWC). Returns a summary with
        * the landmark count + bounding box, confirming decode on real data.
        */
        @JvmStatic
        fun faceDetectOnRgb(model: ByteArray, rgb: FloatArray, side: Int): String =
            nativeFaceDetectOnRgb(model, rgb, side)

        /**
        * GPU texture-in bring-up (ADR-0049): uploads [rgb] once to a GL texture,
        * then loops the compute-shader preprocess + on-GPU inference. Returns a
        * summary with landmark count/bbox and cold/warm latency.
        */
        @JvmStatic
        fun faceDetectViaTexture(model: ByteArray, rgb: FloatArray, side: Int): String =
            nativeFaceDetectViaTexture(model, rgb, side)
    }
}
