package com.example.audio_video_framework_demo.studio

import android.app.Application
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import com.example.audio_video_framework_demo.shared.AvfLog
import androidx.lifecycle.viewModelScope
import com.example.audio_video_framework_demo.studio.engine.TimelineEngine
import com.example.audio_video_framework_demo.studio.model.ClipKeyframe
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.model.EditProject
import com.example.audio_video_framework_demo.studio.model.EffectCatalog
import com.example.audio_video_framework_demo.studio.model.EffectSegment
import com.example.audio_video_framework_demo.studio.model.ProjectEdit
import com.example.audio_video_framework_demo.studio.model.TrackKind
import com.example.audio_video_framework_demo.studio.model.apply
import com.example.audio_video_framework_demo.studio.model.mapClip
import com.example.audio_video_framework_demo.studio.ui.StudioTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Owns the host Timeline ([EditProject]) and drives the native [TimelineEngine]
 * (ADR-0001). The UI sends [EditorIntent]s; project edits run the pure reducer,
 * snapshot for undo, and schedule a debounced rebuild; transport/selection touch
 * only [StudioUiState].
 */
class StudioViewModel(app: Application) : AndroidViewModel(app) {

    private val engine = TimelineEngine()
    private val _state = MutableStateFlow(StudioUiState())
    val state: StateFlow<StudioUiState> = _state.asStateFlow()

    // Filmstrip "Anchor Presented" as an EVENT stream, NOT a state field: two
    // renderers can present in the SAME frame (e.g. the visible band's first paint
    // + the spare's), and a single coalescing StateFlow value would drop all but
    // the last — losing the swap trigger and wedging pendingAnchor forever
    // (ADR-0044). A buffered SharedFlow delivers every anchor so the host's
    // double-buffer swap sees the one it's waiting for.
    private val _filmPresented = MutableSharedFlow<Long>(
        extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val filmPresented: SharedFlow<Long> = _filmPresented.asSharedFlow()

    private val undoStack = ArrayDeque<EditProject>()
    private val redoStack = ArrayDeque<EditProject>()

    private var rebuildJob: Job? = null
    // One-shot 文字→动画 entrance preview (剪映: tapping a preset plays it once).
    // Held so a re-tap / manual transport cancels the pending timed pause.
    private var previewJob: Job? = null
    // Generation token for the background reverse task (倒放). Bumped on start and
    // cancel so a stale onProgress/onDone from a cancelled task is ignored and never
    // touches the transient editor a newer task may own.
    private var reverseGen = 0
    // Undo base for an in-flight 样式/花字 restyle gesture (剪映 live_one_undo):
    // snapshotted on the first SetTextStyleLive, drained by SetTextStyleCommit so
    // a whole slider drag collapses into ONE undo entry. Null = no open gesture.
    private var styleSessionBase: EditProject? = null
    // Undo base for an in-flight 转场时长 drag (剪映 live_one_undo): snapshotted on the
    // first SetTransitionDurationLive, drained by SetTransitionDurationCommit so a
    // whole slider drag collapses into ONE undo entry. Null = no open gesture.
    private var transitionSessionBase: EditProject? = null
    // Coalescing live restyle reconcile (剪映 实时响应): a debounce only fires after
    // the finger STOPS, so a continuous drag would show nothing until release. This
    // reconciles back-to-back while the value keeps changing, landing on the latest.
    private var styleLiveJob: Job? = null
    @Volatile private var liveReconcileDirty = false
    private var clipSeq = 0
    private var textTrackPlaced = false

    // Ignore poll positions briefly after a seek (stale reads).
    @Volatile private var pollGuardUntilMs = 0L
    private fun guardPoll() { pollGuardUntilMs = SystemClock.uptimeMillis() + 350L }

    // --- Smooth playback clock (剪映-style) ---------------------------------
    // The on-screen playhead (and, through it, the ruler + filmstrip) is advanced
    // every vsync by EXTRAPOLATING wall-clock elapsed time from the last native
    // position sample, instead of stepping to engine.positionMs() on a 200ms poll.
    // Stepping made the timeline lurch 5×/sec ("一顿一顿"); free-running the clock
    // at display refresh and only re-syncing to the native clock periodically (or
    // on large drift) keeps the scroll perfectly smooth. rate is 1.0 (the timeline
    // playhead advances in real time regardless of per-clip 变速).
    private var playBaseUs = -1L        // last native-synced timeline position
    private var playBaseNanos = 0L      // frame-clock time (ns) that base was set
    private var lastResyncMs = 0L       // last native re-sync (uptime ms)
    private var frameScheduled = false
    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        frameScheduled = false
        if (tickPlayhead(frameTimeNanos)) scheduleFrame()
    }
    private fun scheduleFrame() {
        if (frameScheduled) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    init {
        engine.setWorkDir(app.cacheDir.absolutePath)
        engine.setFont(loadFontOrNull(app))
        engine.events = object : TimelineEngine.Events {
            override fun onFirstFrame() {
                val durMs = engine.durationMs()
                AvfLog.info(TAG, "onFirstFrame durMs=$durMs playhead=${_state.value.playheadUs}")
                _state.update {
                    it.copy(
                        isRebuilding = false,
                        durationUs = if (durMs > 0) durMs * 1000 else it.project.durationUs,
                    )
                }
            }
            override fun onError(code: Int, message: String) {
                _state.update { it.copy(isRebuilding = false, message = "错误($code): $message") }
            }
            override fun onEos() {
                AvfLog.info(TAG, "onEos -> pin playhead=${_state.value.durationUs}")
                // 剪映 behaviour: reaching the end pauses. We must pause the NATIVE
                // editor too, not just flip the UI flag — otherwise tl_playing stays
                // true and the next (paused-looking) scrub takes seek()'s playing
                // branch, re-anchoring audio and resuming playback (sound keeps
                // playing while the user believes they're paused).
                engine.pause()
                _state.update { it.copy(isPlaying = false, playheadUs = it.durationUs) }
            }
            override fun onExportProgress(progress: Double) {
                _state.update { it.copy(exportProgress = progress.toFloat()) }
            }
            override fun onExportDone(success: Boolean, message: String) {
                _state.update { it.copy(exporting = false, message = if (success) "导出完成" else "导出失败: $message") }
                // Export tears down the preview graph; rebuild to restore it.
                viewModelScope.launch { rebuildNow() }
            }
            override fun onFilmstripAnchorPresented(anchorUs: Long) {
                // Fires on a render thread. Emit as an event (tryEmit is non-
                // suspending + thread-safe) so co-incident presents from BOTH
                // renderers are each delivered — the Timeline's double-buffer state
                // machine matches this against its pending anchor and swaps
                // flash-free (ADR-0044 / ADR-0007).
                _filmPresented.tryEmit(anchorUs)
            }
        }
    }

    fun onSurfaceAvailable(surface: Surface) {
        AvfLog.info(TAG, "onSurfaceAvailable")
        // Live-rebind onto the existing editor (app background→foreground / media-
        // picker round-trip): the native GL sink swaps its EGL window surface in
        // place — no rebuild, no timeline reload, no black gap. Only when there is
        // no live editor yet (cold start) do we fall back to a debounced build.
        if (engine.rebindSurface(surface)) {
            AvfLog.info(TAG, "onSurfaceAvailable: rebound live editor in place")
            return
        }
        // Cold start: rebindSurface already stashed the surface. Debounced (not
        // rebuildNow): if an import commit just scheduled a rebuild too, the two
        // coalesce into ONE rebuild instead of one tearing down the other's
        // freshly-prepared editor mid-preroll.
        scheduleRebuild()
    }

    fun onSurfaceDestroyed() {
        // Detach the native sink so its render thread stops drawing to the dead
        // window; keep the editor / decoders / timeline alive for the imminent
        // onSurfaceAvailable → rebind.
        engine.detachSurface()
    }

    fun dispatch(intent: EditorIntent) {
        when (intent) {
            is EditorIntent.Import -> onImport(intent.sources)
            is EditorIntent.ImportOverlay -> onImportOverlay(intent.sources)
            EditorIntent.SplitAtPlayhead -> onSplit()
            EditorIntent.FreezeAtPlayhead -> onFreeze()
            EditorIntent.DeleteSelected -> onDelete()
            EditorIntent.DuplicateSelected -> onDuplicate()
            is EditorIntent.MoveSelected -> selected()?.let { commit(_state.value.project.apply(ProjectEdit.Move(it.id, intent.toTimelineUs))) }
            is EditorIntent.MoveClipToTrack -> onMoveClipToTrack(intent)
            is EditorIntent.TrimSelected -> selected()?.let { commit(_state.value.project.apply(ProjectEdit.Trim(it.id, intent.newSourceInUs, intent.newSourceOutUs))) }
            is EditorIntent.SetSpeedSelected -> selected()?.let { commit(_state.value.project.apply(ProjectEdit.SetSpeed(it.id, intent.speed, intent.pitchFollow))) }
            EditorIntent.ReverseSelected -> onReverse()
            EditorIntent.CancelReverse -> onCancelReverse()
            is EditorIntent.AddText -> onAddText(intent.text)
            EditorIntent.TextSessionStart -> onTextSessionStart()
            is EditorIntent.TextInput -> onTextInput(intent.content)
            EditorIntent.TextInputDone -> onTextInputDone()
            is EditorIntent.SetTextAnimSelected -> onSetTextAnim(intent.textAnim)
            is EditorIntent.SetTextStyleLive -> onSetTextStyleLive(intent.textStyle)
            is EditorIntent.SetTextStyleCommit -> onSetTextStyleCommit(intent.textStyle)
            is EditorIntent.SetCanvasRatio -> commit(_state.value.project.apply(ProjectEdit.SetCanvasSize(intent.width, intent.height)))
            EditorIntent.Undo -> onUndo()
            EditorIntent.Redo -> onRedo()

            EditorIntent.PlayPause -> onPlayPause()
            is EditorIntent.Seek -> onSeek(intent.toTimelineUs, intent.interactive)
            is EditorIntent.StepFrames -> onStep(intent.frames)

            is EditorIntent.TransformLive ->
                onTransformLive(intent.scale, intent.translateX, intent.translateY, intent.rotationDeg)
            is EditorIntent.TransformCommit ->
                onTransformCommit(intent.scale, intent.translateX, intent.translateY, intent.rotationDeg)
            EditorIntent.ToggleKeyframe -> onToggleKeyframe()
            EditorIntent.ClearKeyframes -> onClearKeyframes()
            is EditorIntent.SetOpacitySelected -> onSetOpacity(intent.opacity)

            is EditorIntent.Select -> onSelect(intent.clipId)
            is EditorIntent.SelectBoundary -> onSelectBoundary(intent.afterClipId)
            is EditorIntent.SetTransitionSelected -> onSetTransition(intent.name, intent.durationUs)
            is EditorIntent.ApplyTransitionToAll -> onApplyTransitionToAll(intent.name, intent.durationUs)
            is EditorIntent.SetTransitionDurationLive -> onSetTransitionDurationLive(intent.durationUs)
            is EditorIntent.SetTransitionDurationCommit -> onSetTransitionDurationCommit(intent.durationUs)

            is EditorIntent.AddEffectAtPlayhead -> onAddEffect(intent.effectName)
            is EditorIntent.SelectEffect -> onSelectEffect(intent.id)
            is EditorIntent.SetEffectSelected -> onSetEffect(intent.effectName)
            is EditorIntent.MoveSelectedEffect -> _state.value.selectedEffectId?.let { commit(_state.value.project.apply(ProjectEdit.MoveEffect(it, intent.toStartUs, intent.toLane))) }
            is EditorIntent.TrimSelectedEffect -> _state.value.selectedEffectId?.let { commit(_state.value.project.apply(ProjectEdit.TrimEffect(it, intent.newStartUs, intent.newDurationUs))) }
            is EditorIntent.SetEffectIntensityLive -> onSetEffectIntensityLive(intent.intensity)
            is EditorIntent.SetEffectIntensityCommit -> onSetEffectIntensityCommit(intent.intensity)
            EditorIntent.DeleteSelectedEffect -> onDeleteEffect()
            EditorIntent.DuplicateSelectedEffect -> onDuplicateEffect()
            EditorIntent.SplitSelectedEffect -> onSplitEffect()
            is EditorIntent.SelectTool -> _state.update { it.copy(activeTool = intent.toolId) }
            is EditorIntent.SetZoom -> _state.update { it.copy(pxPerSecond = intent.pxPerSecond.coerceIn(MIN_PPS, MAX_PPS)) }
            is EditorIntent.SetFilmstripView ->
                engine.setFilmstripView(
                    intent.visibleLoUs / 1000L,
                    intent.visibleHiUs / 1000L,
                    intent.pxPerSecond.toDouble(),
                )
            is EditorIntent.SetFilmstripAnchor -> engine.setFilmstripAnchor(intent.target, intent.centerUs)
            is EditorIntent.SetFilmstripSurface -> engine.setFilmstripSurface(intent.target, intent.surface)
            is EditorIntent.SetFilmstripOverlayLayout ->
                engine.setFilmstripOverlayLayout(
                    intent.trackIds.toTypedArray(), intent.ys.toFloatArray(), intent.hs.toFloatArray(),
                )
            is EditorIntent.SetFilmstripTrim ->
                engine.setFilmstripTrim(
                    intent.clipId, intent.active, intent.startUs, intent.sourceInUs,
                    intent.sourceOutUs, intent.stillDurationUs, intent.speed,
                )

            EditorIntent.Export -> onExport()
            EditorIntent.ConsumeMessage -> _state.update { it.copy(message = null) }
        }
    }

    // --- project edits ---------------------------------------------------

    private fun onImport(sources: List<ImportSource>) {
        if (sources.isEmpty()) return
        val clips = sources.map { s ->
            if (s.isImage) {
                // Image Clip (CONTEXT "Image Clip"): a still holding the decoded
                // file; no media source. Probed pixel dims let its canvas box hug
                // the picture directly (no native measure needed, unlike text).
                EditClip(
                    id = nextClipId(),
                    sourceUri = "",
                    imageUri = s.path,
                    stillDurationUs = DEFAULT_IMAGE_US,
                    sourceWidth = s.width,
                    sourceHeight = s.height,
                )
            } else {
                EditClip(
                    id = nextClipId(),
                    sourceUri = s.path,
                    sourceInUs = 0L,
                    sourceOutUs = -1L,
                    sourceDurationUs = s.durationUs,
                    sourceWidth = s.width,
                    sourceHeight = s.height,
                )
            }
        }
        commit(_state.value.project.apply(ProjectEdit.Import(clips)))
    }

    /** 画中画 (ADR-0006): import video/image sources as OVERLAY clips. Each lands
     *  on an Overlay lane at the playhead, default-centered & scaled to 50% (dst
     *  stays full-canvas so the source aspect-fits, then the Layout transform
     *  shrinks it — ADR-0034). The first one is auto-selected so the canvas box is
     *  ready to drag/scale (ADR-0003). */
    private fun onImportOverlay(sources: List<ImportSource>) {
        if (sources.isEmpty()) return
        val at = _state.value.playheadUs
        var project = _state.value.project
        var firstId: String? = null
        for (s in sources) {
            val id = nextClipId()
            if (firstId == null) firstId = id
            val clip = if (s.isImage) {
                EditClip(
                    id = id,
                    sourceUri = "",
                    imageUri = s.path,
                    stillDurationUs = DEFAULT_IMAGE_US,
                    timelineStartUs = at,
                    sourceWidth = s.width,
                    sourceHeight = s.height,
                    scale = OVERLAY_DEFAULT_SCALE,
                )
            } else {
                EditClip(
                    id = id,
                    sourceUri = s.path,
                    sourceInUs = 0L,
                    sourceOutUs = -1L,
                    sourceDurationUs = s.durationUs,
                    timelineStartUs = at,
                    sourceWidth = s.width,
                    sourceHeight = s.height,
                    scale = OVERLAY_DEFAULT_SCALE,
                )
            }
            project = project.apply(ProjectEdit.AddOverlay(clip))
        }
        commit(project)
        firstId?.let { id -> _state.update { it.copy(selectedClipId = id) } }
    }

    private fun onSplit() {
        val st = _state.value
        val target = st.selectedClip?.takeIf { it.timelineStartUs < st.playheadUs && st.playheadUs < it.timelineEndUs }
            ?: st.project.mainVideoTrack?.clips?.firstOrNull { it.timelineStartUs < st.playheadUs && st.playheadUs < it.timelineEndUs }
        if (target == null) {
            _state.update { it.copy(message = "把播放头移到片段中间再分割") }
            return
        }
        commit(st.project.apply(ProjectEdit.Split(target.id, st.playheadUs, nextClipId())))
    }

    private fun onFreeze() {
        val st = _state.value
        // Freeze the frame under the playhead in the clip it sits inside (the
        // selected one if it qualifies, else the main-track clip at the playhead).
        val target = st.selectedClip
            ?.takeIf { !it.isStill && !it.reversed && it.timelineStartUs < st.playheadUs && st.playheadUs < it.timelineEndUs }
            ?: st.project.mainVideoTrack?.clips?.firstOrNull {
                !it.isStill && !it.reversed && it.timelineStartUs < st.playheadUs && st.playheadUs < it.timelineEndUs
            }
        if (target == null) {
            _state.update { it.copy(message = "把播放头移到视频片段中间再定格") }
            return
        }
        val freezeId = nextClipId()
        commit(
            st.project.apply(
                ProjectEdit.Freeze(
                    clipId = target.id,
                    atTimelineUs = st.playheadUs,
                    freezeClipId = freezeId,
                    rightClipId = nextClipId(),
                    freezeDurationUs = DEFAULT_FREEZE_US,
                ),
            ),
        )
        // Select the new freeze still so the canvas box is ready to manipulate.
        _state.update { it.copy(selectedClipId = freezeId) }
    }

    /**
     * Reverse (倒放, CONTEXT "Reverse" / avf ADR-0031). Toggle the selected media
     * clip between forward and backward playback WITHOUT blocking the UI:
     *  - OFF → forward: the source is always available, so a plain [commit] +
     *    debounced rebuild swaps back (reconcile reopens the forward source).
     *  - forward → ON: the reversed rendition must be materialized BEFORE prepare()
     *    or a reconcile would fail fast. So we DON'T flip the live model yet — it
     *    stays forward (and fully editable / playable) while the rendition is built
     *    in the BACKGROUND on a transient editor. Only [reversingClipId] marks the
     *    clip「倒放中」on the timeline. When materialization finishes we [commit] the
     *    reversed flag against the CURRENT project, so the preview auto-swaps to
     *    backward playback with one undo entry.
     * No-op on a still (Text / Image / Freeze) — nothing to reverse.
     */
    private fun onReverse() {
        val st = _state.value
        val clip = st.selectedClip?.takeIf { !it.isStill }
            ?: run { _state.update { it.copy(message = "请先选择一个视频片段") }; return }

        if (clip.reversed) {
            // Un-reverse: forward source is always present → normal commit + rebuild.
            commit(st.project.apply(ProjectEdit.SetReversed(clip.id, false)))
            return
        }

        // One background materialization at a time (the rest of the UI stays live).
        if (st.reversingClipId != null) {
            _state.update { it.copy(message = "有片段正在倒放，请稍候") }
            return
        }
        // Materialize against a project where THIS clip is reversed, but keep the
        // live model forward until it's ready (so any edit-driven rebuild meanwhile
        // still prepares OK — the reversed clip has no rendition yet).
        val reversedProject = st.project.apply(ProjectEdit.SetReversed(clip.id, true))
        if (reversedProject === st.project) return   // reducer rejected it
        val clipId = clip.id
        val gen = ++reverseGen   // token so a cancelled/superseded onDone is ignored
        _state.update {
            it.copy(reversingClipId = clipId, reverseProgress = 0f)
        }
        val started = engine.materializeReversals(
            reversedProject,
            onProgress = { p ->
                // Only the live task drives the pill (a stale one was cancelled).
                if (gen == reverseGen) {
                    _state.update { it.copy(reverseProgress = p.toFloat().coerceIn(0f, 1f)) }
                }
            },
            onDone = { success, message ->
                // Fired on the native notify thread; hop to the main scope to touch
                // the editor + drive the auto-swap (mirrors onExportDone).
                viewModelScope.launch {
                    // A cancel / newer task superseded this one: it already owns and
                    // released the transient editor, so do nothing here.
                    if (gen != reverseGen) return@launch
                    engine.releaseReverseEditor()
                    _state.update { it.copy(reversingClipId = null, reverseProgress = 0f) }
                    if (!success) {
                        _state.update { it.copy(message = "倒放失败: $message") }
                        return@launch
                    }
                    // Auto-swap: flip the clip reversed against the CURRENT project
                    // (it may have been trimmed / moved meanwhile — source_uri, and
                    // thus the cached rendition, is unchanged). Skip if it's gone or
                    // already reversed. commit() debounce-rebuilds → prepare finds
                    // the rendition → the preview plays it backwards.
                    val cur = _state.value.project
                    val live = cur.findClip(clipId)
                    if (live != null && !live.isStill && !live.reversed) {
                        commit(cur.apply(ProjectEdit.SetReversed(clipId, true)))
                    }
                }
            },
        )
        if (!started) {
            _state.update { it.copy(reversingClipId = null, reverseProgress = 0f, message = "倒放启动失败") }
        }
    }

    /**
     * Cancel the in-flight background reverse task (剪映 任务面板的 ✕). Bumps
     * [reverseGen] so the in-flight onProgress/onDone become stale no-ops, releases
     * the transient editor (which cancels native materialization), and clears the
     * pill. The live clip was never flipped, so nothing to roll back.
     */
    private fun onCancelReverse() {
        if (_state.value.reversingClipId == null) return
        reverseGen++
        engine.releaseReverseEditor()
        _state.update { it.copy(reversingClipId = null, reverseProgress = 0f, message = "已取消倒放") }
    }

    private fun onDelete() {
        val sel = selected() ?: return
        commit(_state.value.project.apply(ProjectEdit.Delete(sel.id)))
        _state.update { it.copy(selectedClipId = null) }
    }

    private fun onDuplicate() {
        val sel = selected() ?: return
        // Duplicate stays on the SAME track family as the source: a main-track
        // clip appends to the gapless main track (Import); a text / 画中画 overlay
        // clip is re-added onto an overlay lane (AddText / AddOverlay) — placed at
        // the original's end so it lands back on the same lane (no overlap).
        val kind = _state.value.project.trackOf(sel.id)?.kind
        val copy = sel.copy(id = nextClipId(), timelineStartUs = sel.timelineEndUs)
        val edit = when (kind) {
            TrackKind.Text -> ProjectEdit.AddText(copy)
            TrackKind.Overlay -> ProjectEdit.AddOverlay(copy)
            else -> ProjectEdit.Import(listOf(copy))
        }
        commit(_state.value.project.apply(edit))
    }

    /** A fresh Text Clip at [atUs] with the demo's default style/placement. */
    private fun newTextClip(id: String, content: String, atUs: Long) = EditClip(
        id = id,
        sourceUri = "",
        text = content,
        stillDurationUs = DEFAULT_TEXT_US,
        timelineStartUs = atUs,
        textSizeFrac = 0.08f,
        // Fill colour now lives in TextStyle (ADR-0036 merge); a fresh clip starts
        // with the default opaque-white solid fill and no decorations.
        textStyle = com.example.audio_video_framework_demo.TextStyle(),
        // 剪映: a new text clip spawns CENTERED in the frame. The dst rect is the
        // full width (dstX=0,dstW=1 → horizontally centred text) and a 0.18-tall
        // band vertically centred: dstY = (1 - dstH) / 2.
        dstY = (1f - 0.18f) / 2f,
        dstH = 0.18f,
    )

    /** 长按换轨 (ADR-0005): commit a cross-track move. A null target mints a fresh
     *  text lane id (avoiding collisions) so the reducer/engine see a concrete id
     *  and the new lane is created in place. */
    private fun onMoveClipToTrack(intent: EditorIntent.MoveClipToTrack) {
        val p = _state.value.project
        if (p.findClip(intent.clipId) == null) return
        // Dropping a clip onto a brand-new lane (null target) when it is the SOLE
        // occupant of its current lane is pointless: the reducer mints the new lane,
        // the now-empty source lane is dropped, and we collapse straight back to a
        // single lane in the same spot — which reads to the user as the drag
        // "snapping back". Degrade to a plain in-lane time move instead (no churn).
        val src = p.trackOf(intent.clipId)
        if (intent.targetTrackId == null && src != null && src.clips.size == 1) {
            commit(p.apply(ProjectEdit.Move(intent.clipId, intent.toTimelineUs)))
            return
        }
        // The dragged clip's kind picks the overlay-lane family it can mint into:
        // a text clip → Text lanes (MAX_TEXT_LANES); any media clip (video/image
        // 画中画) → Overlay lanes (MAX_OVERLAY_LANES). Media never mints a Text
        // lane and vice-versa — the two families don't mix (ADR-0006).
        val dragged = p.findClip(intent.clipId)!!
        val isText = dragged.isText
        val laneKind = if (isText) TrackKind.Text else TrackKind.Overlay
        val laneCap = if (isText) EditProject.MAX_TEXT_LANES else EditProject.MAX_OVERLAY_LANES
        val lanePrefix = if (isText) EditProject.TEXT_TRACK_PREFIX else EditProject.OVERLAY_TRACK_PREFIX
        // 剪映 overlay-lane cap: never mint a brand-new lane beyond the cap.
        // Degrade to a plain in-lane time move so the drag still does something sane.
        if (intent.targetTrackId == null &&
            p.tracks.count { it.kind == laneKind } >= laneCap) {
            commit(p.apply(ProjectEdit.Move(intent.clipId, intent.toTimelineUs)))
            return
        }
        val targetId = intent.targetTrackId ?: run {
            val existing = p.tracks.map { it.id }.toSet()
            var n = p.tracks.count { it.kind == laneKind }
            var id = lanePrefix + n
            while (id in existing) { n++; id = lanePrefix + n }
            id
        }
        commit(p.apply(ProjectEdit.MoveToTrack(intent.clipId, targetId, intent.toTimelineUs)))
    }

    private fun onAddText(text: String) {
        val st = _state.value
        var clip = newTextClip(nextClipId(), text, st.playheadUs)
        // Best-effort: measure the rendered text box so the canvas selection box
        // hugs it (ADR-0003 demo Phase 2). Null when no editor/font yet — onSelect
        // backfills lazily after the next rebuild.
        measureTextDims(clip)?.let { (w, h) -> clip = clip.copy(sourceWidth = w, sourceHeight = h) }
        textTrackPlaced = true
        commit(st.project.apply(ProjectEdit.AddText(clip)))
    }

    // --- live text editing session (剪映 输入即显示, demo step 1) -----------
    // The text panel streams every keystroke here so the picture updates as you
    // type (a debounced warm Reconcile re-renders the Text Pass; its Glyph Atlas
    // survives the in-place reconcile, so only the just-typed glyph costs MSDF).
    // [textSessionBase] snapshots the project at session start so the whole burst
    // of keystrokes collapses into ONE undo entry on [onTextInputDone].
    private var textSessionClipId: String? = null
    private var textSessionBase: EditProject? = null
    // Diagnostic: did the session start by ADDING a new text clip (structural,
    // track-count change) vs editing a selected one? Lets the timing logs tell
    // "first-char cost = build text track" apart from "= MSDF".
    private var textSessionWasAdd: Boolean = false

    /** Pre-open the text session when the panel appears (before any keystroke):
     *  create the draft Text Clip + its lane in the HOST project so the session
     *  is ready, but do NOT rebuild yet. The track lands in native on the first
     *  keystroke via the now-cheap additive reconcile (ADR-0005). The old design
     *  rebuilt here to hide the ~237ms structural rebuild behind the panel-open
     *  animation, but additive track-add removed that cost — and rebuilding while
     *  the panel-open layout churns the preview Surface tore the editor down
     *  (set_preview_surface 0x0 → "preview rebuild failed"). No-op if a session is
     *  already open. */
    private fun onTextSessionStart() {
        if (textSessionClipId != null) return
        // 剪映 contextual 文字 tool:
        //  - A Text Clip is SELECTED → re-open it for editing (样式/花字/动画 act on
        //    the existing clip). Keep the selection so startTextSession targets it.
        //  - Otherwise (nothing, or a non-text clip, selected) → spawn a fresh text
        //    clip; clear any stale selection so the edit-vs-create check adds a new
        //    one. Real-time typing then builds it; no explicit「新建文本」is needed.
        val editingExisting = _state.value.selectedClip?.isText == true
        if (!editingExisting) {
            _state.update { it.copy(selectedClipId = null) }
        }
        startTextSession("")
    }

    private fun onTextInput(content: String) {
        val firstOfSession = textSessionClipId == null
        val targetId = textSessionClipId ?: startTextSession(content)
        // Live content update (no undo push); the debounced Reconcile shows it.
        setProject(_state.value.project.apply(ProjectEdit.SetText(targetId, content)))
        AvfLog.info(TAG, "[txt] keystroke len=${content.length} firstOfSession=$firstOfSession " +
            "structuralAdd=${firstOfSession && textSessionWasAdd}")
        scheduleRebuild()
    }

    /** Open a text editing session and return the clip it targets: the selected
     *  Text Clip if one is selected (edit), else a freshly created draft at the
     *  playhead (create). The draft is NOT pushed onto undo and NOT auto-selected,
     *  so the live TextField stays stable while typing. */
    private fun startTextSession(content: String): String {
        textSessionBase = _state.value.project
        val sel = _state.value.selectedClip?.takeIf { it.isText }
        val id = if (sel != null) {
            textSessionWasAdd = false
            sel.id
        } else {
            val clip = newTextClip(nextClipId(), content, _state.value.playheadUs)
            textTrackPlaced = true
            textSessionWasAdd = true
            setProject(_state.value.project.apply(ProjectEdit.AddText(clip)))
            clip.id
        }
        textSessionClipId = id
        // Surface the session target so the text field binds to it (not the
        // selection); lets 「新建文本」 swap the field over to the new draft.
        _state.update { it.copy(editingTextClipId = id) }
        return id
    }

    private fun onTextInputDone() {
        val id = textSessionClipId ?: return
        val base = textSessionBase
        textSessionClipId = null
        textSessionBase = null
        _state.update { it.copy(editingTextClipId = null) }
        val clip = _state.value.project.findClip(id)
        if (clip == null || clip.text.isNullOrBlank()) {
            // Empty draft / cleared text: cancel back to the session base so a blank
            // clip never lingers, and no undo entry is recorded.
            base?.let { setProject(it); scheduleRebuild() }
            return
        }
        // Coalesce the whole typing burst into ONE undo entry (base -> final).
        if (base != null) {
            undoStack.addLast(base)
            if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
            redoStack.clear()
        }
        // Select the finished clip and backfill its measured box for the canvas.
        var p = _state.value.project
        measureTextDims(clip)?.let { (w, h) -> p = p.mapClip(id) { it.copy(sourceWidth = w, sourceHeight = h) } }
        setProject(p)
        _state.update { it.copy(selectedClipId = id) }
        AvfLog.info(TAG, "text session done clip=$id len=${clip.text.length}")
    }

    /** Apply a 文字→动画 preset to the text clip the page is currently editing
     *  (剪映: the 动画 sub-tab acts on the text being edited). Targets the live
     *  text session clip, falling back to a selected Text Clip; a no-op when
     *  neither exists. One discrete tap → one undo + a warm Reconcile that stages
     *  the anim into the core's text_anim (issue 0038). */
    private fun onSetTextAnim(textAnim: com.example.audio_video_framework_demo.TextAnim) {
        val id = _state.value.editingTextClipId
            ?: _state.value.selectedClip?.takeIf { it.isText }?.id
            ?: return
        // Record undo + set the project, but DRIVE THE REBUILD OURSELVES instead of
        // commit()'s debounced scheduleRebuild — that path ends with isPlaying=false
        // and would kill the preview we are about to start. (One discrete tap = one
        // undo entry, same as before.)
        undoStack.addLast(_state.value.project)
        if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
        redoStack.clear()
        setProject(_state.value.project.apply(ProjectEdit.SetTextAnim(id, textAnim)))

        // 剪映: selecting an entrance animation immediately plays it ONCE so you see
        // the glyphs animate in. Stage the anim via a LIGHTWEIGHT warm reconcile
        // (no rebuildNow spinner / isPlaying churn — that flicker made taps feel
        // unresponsive), then seek to the clip's start and play through the
        // entrance window, then pause on the settled result. 无 (empty anim) just
        // reconciles. We replay even when re-tapping the same preset.
        previewJob?.cancel()
        styleLiveJob?.cancel()
        previewJob = viewModelScope.launch {
            reconcileLive()
            if (!engine.isPrepared) return@launch
            val clip = _state.value.project.findClip(id) ?: return@launch
            if (textAnim.isEmpty()) {
                // No entrance to preview; just make sure we're paused at the clip.
                engine.pause()
                _state.update { it.copy(isPlaying = false) }
                return@launch
            }
            val startUs = clip.timelineStartUs
            val glyphs = clip.text?.let { it.codePointCount(0, it.length) } ?: 0
            val windowUs = textAnimPreviewWindowUs(textAnim, glyphs)

            // The entrance lives in the clip's first frames (clip-relative t≈0). A
            // naive seek(startUs)+play() skips it entirely — the glyphs are already
            // settled by the first on-screen frame — for two reasons:
            //   1. A paused seek lands ASYNC on the timeline worker; play() resumes
            //      from the still-stale tl_last_applied (and, when audio isn't
            //      re-anchored, the audio master clock keeps its old position), so
            //      playback starts far past the clip. We must WAIT for the seek to
            //      actually land before calling play().
            //   2. Even from the right spot the decoder + clock need ~200ms to reach
            //      steady state, so the first PRESENTED frame is already past t=0.
            // Both are exactly what the manual "seek a bit BEFORE the text, then
            // play" avoids, so mirror it: start a short lead-in ahead of the clip
            // (pipeline is warm by the time the playhead crosses t=0) and only play
            // once the seek has settled.
            val leadInUs = 100_000L
            val playFromUs = (startUs - leadInUs).coerceAtLeast(0L)
            val actualLeadUs = startUs - playFromUs
            engine.seekMs(playFromUs / 1000L, interactive = false)
            guardPoll()
            _state.update { it.copy(playheadUs = playFromUs) }
            awaitSeekSettled(playFromUs)
            _state.update { it.copy(isPlaying = true) }
            engine.play()
            delay((actualLeadUs + windowUs) / 1000L)
            engine.pause()
            _state.update { it.copy(isPlaying = false, playheadUs = startUs + windowUs) }
        }
    }

    /** Suspend until a just-issued paused seek to [targetUs] has actually landed on
     *  the native timeline worker — i.e. positionMs() (tl_last_applied) converges to
     *  the target — or a short budget elapses. A paused seek is applied
     *  asynchronously; play() before it lands resumes from the stale prior position,
     *  which is what made the 文字→动画 entrance preview skip the animation. The
     *  deadline keeps the one-shot preview from hanging if the landing frame settles
     *  a little off the exact target (sparse keyframes). */
    private suspend fun awaitSeekSettled(targetUs: Long) {
        val tolUs = 120_000L
        // Budget must cover a cold paused seek+decode (keyframe → target) right
        // after a warm rebuild, else the deadline fires and the caller's play()
        // resumes from the STALE pre-seek position — past the transition window,
        // so the blend animation is skipped. 700ms was too tight under that load;
        // 2.5s comfortably covers a cold decode while still bounding a genuine hang.
        val deadline = SystemClock.uptimeMillis() + 2500L
        while (SystemClock.uptimeMillis() < deadline) {
            val posMs = engine.positionMs()
            if (posMs >= 0 && kotlin.math.abs(posMs * 1000L - targetUs) <= tolUs) return
            delay(16L)
        }
    }

    /** Rough on-screen length of [anim]'s entrance for [glyphCount] glyphs: the
     *  latest curve keyframe + the per-glyph stagger across all glyphs, then padded
     *  and clamped so even a 1 ms 打字机 step stays watchable and a long stagger
     *  doesn't run forever. Drives the one-shot 文字→动画 preview window. */
    private fun textAnimPreviewWindowUs(
        anim: com.example.audio_video_framework_demo.TextAnim,
        glyphCount: Int,
    ): Long {
        val maxKeyUs = listOf(
            anim.opacityKeys, anim.scaleKeys, anim.translateXKeys,
            anim.translateYKeys, anim.rotationKeys,
        ).flatten().maxOfOrNull { it.first } ?: 0L
        val staggerUs = anim.staggerStepUs * (glyphCount - 1).coerceAtLeast(0)
        return (maxKeyUs + staggerUs + 250_000L).coerceIn(800_000L, 3_000_000L)
    }

    /** The text clip the 样式/花字 tab acts on: the live session clip, else a
     *  selected Text Clip; null when neither exists. */
    private fun styleTargetId(): String? =
        _state.value.editingTextClipId
            ?: _state.value.selectedClip?.takeIf { it.isText }?.id

    /** Live restyle during a drag (剪映 实时响应 + 边滑边生效): no undo push, a
     *  THROTTLED warm reconcile updates the picture continuously. Lazily snapshots
     *  the pre-gesture project so the matching [onSetTextStyleCommit] collapses the
     *  whole drag into one undo. */
    private fun onSetTextStyleLive(style: com.example.audio_video_framework_demo.TextStyle) {
        val id = styleTargetId() ?: return
        if (styleSessionBase == null) styleSessionBase = _state.value.project
        // Re-measure live off the DECORATION-FREE base box (measureTextDims strips
        // 描边/阴影/发光/背景). This is safe AND correct both ways: 装饰 sliders leave
        // base unchanged so the box stays put (no inverse scaling), while 间距/对齐/
        // 换行 change base so the box tracks the finger during the drag.
        setProject(projectWithRestyleMeasured(id, style))
        // 实时调样式 热路径 (rule: native hot path > warm reconcile). Push the new
        // style AND the (possibly rescaled) dst straight onto the live Text Clip in
        // native and re-composite — no timeline diff at all. Both the texture
        // re-raster and the new dst land on the same composite, so even 描边/阴影/
        // 发光 粗细 track the finger with zero reconcile. Fall back to a warm
        // reconcile only if the clip isn't live yet (e.g. before prepare settled).
        val c = _state.value.project.findClip(id)
        val pushed = c != null &&
            engine.setClipTextStyle(id, style, c.dstX, c.dstY, c.dstW, c.dstH)
        if (!pushed) scheduleLiveReconcile()
    }

    /** Commit a restyle (slider released / discrete swatch·switch·preset tap):
     *  collapse the gesture into ONE undo entry (base → final), then warm-reconcile.
     *  A discrete tap with no open Live gesture snapshots the current project as the
     *  base, so it is still exactly one undo. */
    private fun onSetTextStyleCommit(style: com.example.audio_video_framework_demo.TextStyle) {
        val id = styleTargetId() ?: return
        val base = styleSessionBase ?: _state.value.project
        styleSessionBase = null
        styleLiveJob?.cancel()
        undoStack.addLast(base)
        if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
        redoStack.clear()
        // Re-measure the DECORATION-FREE base box for the committed style so the
        // canvas selection box picks up size-affecting fields (间距/对齐/换行). It is
        // invariant under 描边/阴影/发光/背景 (measureTextDims strips them, per
        // ADR-0038), so those commits leave the box put — matching the render.
        setProject(projectWithRestyleMeasured(id, style))
        scheduleRebuild()
    }

    /** [projectWithRestyle] + a re-measure of the Text Clip's DECORATION-FREE base
     *  box (see [measureTextDims]), stored on sourceWidth/Height so the canvas
     *  selection box picks up size-affecting fields (间距/对齐/换行) while staying put
     *  under 描边/阴影/发光/背景. Falls back to the un-measured project if the engine
     *  can't measure yet. */
    private fun projectWithRestyleMeasured(
        id: String,
        style: com.example.audio_video_framework_demo.TextStyle,
    ): EditProject {
        val p = projectWithRestyle(id, style)
        val c = p.findClip(id) ?: return p
        val dims = measureTextDims(c) ?: return p
        return p.mapClip(id) { it.copy(sourceWidth = dims.first, sourceHeight = dims.second) }
    }

    /** Apply [style] to clip [id]. The on-screen 字号 is held constant by the engine,
     *  NOT by rescaling dst here: the Text Pass fits the decoration-independent tight
     *  glyph box (base_rect) into dst, so outline/shadow/glow/background grow OUTSIDE
     *  dst and the letter never moves or resizes.
     *
     *  An earlier version rescaled dst by a host-side re-measure of the inked box.
     *  That was inherently jittery — the host measure (measure_text_block) and the
     *  rasterised texture (layout_text_block + expand_to_ink_bounds) round the ink
     *  insets independently, so the fit scale wobbled frame-to-frame while dragging
     *  the 描边 slider. Letting the engine fit the tight box removes the measure and
     *  the wobble entirely. */
    private fun projectWithRestyle(
        id: String,
        style: com.example.audio_video_framework_demo.TextStyle,
    ): EditProject = _state.value.project.apply(ProjectEdit.SetTextStyle(id, style))

    /** The rendered px size of [clip]'s text on the current project canvas, or
     *  null if it isn't a Text Clip or the engine can't measure yet. */
    private fun measureTextDims(clip: EditClip): Pair<Int, Int>? {
        if (!clip.isText) return null
        val p = _state.value.project
        // Measure the DECORATION-FREE base box (the tight glyph box the engine fits
        // into dst, ADR-0038). Outline/shadow/glow/background only spill OUTSIDE it
        // and must NOT feed the box size — else the selection box scales inversely on
        // 描边 and ends up smaller than the text on 背景. Keep size-affecting fields
        // (间距/对齐/换行/fill/gradient) so spacing/wrap still size the box.
        val baseStyle = (clip.textStyle ?: com.example.audio_video_framework_demo.TextStyle()).copy(
            outlineWidth = 0f,
            shadowEnabled = false,
            backgroundEnabled = false,
            glowEnabled = false,
        )
        return engine.measureText(
            content = clip.text!!,
            sizeFrac = clip.textSizeFrac,
            canvasWidth = p.projectWidth,
            canvasHeight = p.projectHeight,
            style = baseStyle,
        )
    }

    private fun onUndo() {
        if (undoStack.isEmpty()) return
        redoStack.addLast(_state.value.project)
        val prev = undoStack.removeLast()
        setProject(prev)
        scheduleRebuild()
    }

    private fun onRedo() {
        if (redoStack.isEmpty()) return
        undoStack.addLast(_state.value.project)
        val next = redoStack.removeLast()
        setProject(next)
        scheduleRebuild()
    }

    private fun commit(newProject: EditProject) {
        undoStack.addLast(_state.value.project)
        if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
        redoStack.clear()
        setProject(newProject)
        scheduleRebuild()
    }

    /** Commit a pure re-parameterisation whose effect is ALREADY live in native
     *  (e.g. a canvas transform streamed via [onTransformLive]). Records undo
     *  history and updates the immutable project but does NOT rebuild/reconcile,
     *  so there is no flash (ADR-0003). */
    private fun commitNoRebuild(newProject: EditProject) {
        undoStack.addLast(_state.value.project)
        if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
        redoStack.clear()
        setProject(newProject)
    }

    // --- canvas direct manipulation (ADR-0003) ---------------------------

    private fun onSelect(clipId: String?) {
        // A clip selection, a Transition Boundary selection, and an Effect Segment
        // selection are mutually exclusive (剪映: the bottom bar shows one context
        // at a time).
        _state.update { it.copy(selectedClipId = clipId, selectedBoundaryId = null, selectedEffectId = null) }
        // 剪映: selecting a clip whose span doesn't cover the playhead seeks into
        // it, so the canvas selection box is always over a visible picture.
        val clip = clipId?.let { _state.value.project.findClip(it) } ?: return
        // Backfill a Text Clip's rendered px size on first select if it wasn't
        // measured at add time (no editor/font yet). Dims only feed the canvas
        // selection box geometry, so update the project silently (no undo/rebuild).
        if (clip.isText && (clip.sourceWidth <= 0 || clip.sourceHeight <= 0)) {
            measureTextDims(clip)?.let { (w, h) ->
                setProject(_state.value.project.mapClip(clip.id) {
                    it.copy(sourceWidth = w, sourceHeight = h)
                })
            }
        }
        val ph = _state.value.playheadUs
        // The native worker composites the frame snapped DOWN to the project
        // composition grid (k·frameUs), NOT the raw µs playhead. At a split the
        // boundary clip.start sits between grid frames, so the grid frame just
        // below the playhead still belongs to the PREVIOUS clip — selecting the
        // right half then shows that clip's picture AND its transform ("content
        // changed but position didn't"). Decide using the grid frame native will
        // actually show, and seek to the first grid frame INSIDE the clip (+half
        // a frame) so ms-truncation and grid-snapping both land within it.
        val frameUs = 1_000_000L / _state.value.project.projectFps.coerceAtLeast(1)
        val gridUs = (ph / frameUs) * frameUs
        val needSeek = gridUs < clip.timelineStartUs || gridUs >= clip.timelineEndUs
        val firstFrameUs = ((clip.timelineStartUs + frameUs - 1L) / frameUs) * frameUs
        val into = (firstFrameUs + frameUs / 2L)
            .coerceAtMost((clip.timelineEndUs - 1L).coerceAtLeast(clip.timelineStartUs))
        if (needSeek) {
            onSeek(into, interactive = false)
        }
    }

    private fun onTransformLive(scale: Float, tx: Float, ty: Float, rot: Float) {
        val id = _state.value.selectedClipId ?: return
        engine.setClipTransform(id, scale, tx, ty, rot)
    }

    // --- transitions (剪映 转场, avf ADR-0029/0030) -----------------------

    private fun onSelectBoundary(afterClipId: String?) {
        _state.update {
            it.copy(
                selectedBoundaryId = afterClipId,
                selectedClipId = null,
                selectedEffectId = null,
                // Open the 转场 panel on select; leave the bar as-is on deselect.
                activeTool = if (afterClipId != null) StudioTools.TRANSITION else it.activeTool,
            )
        }
    }

    private fun onSetTransition(name: String?, durationUs: Long) {
        val boundary = _state.value.selectedBoundaryId ?: return
        val trackId = EditProject.MAIN_VIDEO_TRACK
        val edit = if (name == null) {
            ProjectEdit.RemoveTransition(trackId, boundary)
        } else {
            ProjectEdit.AddTransition(trackId, boundary, name, durationUs)
        }
        // Manual undo + setProject (NOT commit) so we drive the reconcile + one-shot
        // preview ourselves — commit()'s debounced rebuild ends paused and would kill
        // the play. One discrete tap = one undo entry, same as 文字→动画.
        pushUndoAndSet(_state.value.project.apply(edit))
        previewTransition(boundary)
    }

    private fun onApplyTransitionToAll(name: String, durationUs: Long) {
        val track = _state.value.project.mainVideoTrack ?: return
        val clips = track.sortedClips
        if (clips.size < 2) return
        // Every internal boundary = each clip except the last; fold into one undo.
        var p = _state.value.project
        for (i in 0 until clips.size - 1) {
            p = p.apply(ProjectEdit.AddTransition(track.id, clips[i].id, name, durationUs))
        }
        pushUndoAndSet(p)
        // Preview the currently selected boundary (剪映 也会播一遍).
        previewTransition(_state.value.selectedBoundaryId)
    }

    /** Live 转场时长 drag (剪映 跟手 + 边滑边生效): no undo, a native hot path streams
     *  the new window width per slider-move — zero reconcile, no playback (剪映 拖动
     *  时不播). Lazily snapshots the pre-gesture project so the matching
     *  [onSetTransitionDurationCommit] collapses the whole drag into one undo. */
    private fun onSetTransitionDurationLive(durationUs: Long) {
        val boundary = _state.value.selectedBoundaryId ?: return
        val track = _state.value.project.mainVideoTrack ?: return
        // 无 (no transition here) has nothing to size — ignore.
        val existing = track.transitionAfter(boundary) ?: return
        if (transitionSessionBase == null) transitionSessionBase = _state.value.project
        // Re-add at the new width; TransitionMath re-clamps to a legal duration.
        val newProject = _state.value.project.apply(
            ProjectEdit.AddTransition(EditProject.MAIN_VIDEO_TRACK, boundary, existing.name, durationUs),
        )
        setProject(newProject)
        // 转场时长 热路径 (rule: native hot path > warm reconcile). Push the ACTUALLY
        // CLAMPED width straight to the live Compositor — the blend window updates on
        // the next composite with no timeline diff. Fall back to a coalescing warm
        // reconcile only if the clip/transition isn't live yet, or it collapsed to 无.
        val tx = newProject.mainVideoTrack?.transitionAfter(boundary)
        val idx = newProject.mainVideoTrack?.sortedClips?.indexOfFirst { it.id == boundary } ?: -1
        val pushed = tx != null && idx >= 0 &&
            engine.setTransitionDuration(EditProject.MAIN_VIDEO_TRACK, idx, tx.durationUs / 1000L)
        if (!pushed) scheduleLiveReconcile()
    }

    /** Commit a 转场时长 drag (slider released): collapse the gesture into ONE undo
     *  (base → final), persist, then play the window once (剪映 松手播一遍). */
    private fun onSetTransitionDurationCommit(durationUs: Long) {
        val base = transitionSessionBase
        transitionSessionBase = null
        val boundary = _state.value.selectedBoundaryId
        val track = _state.value.project.mainVideoTrack
        val existing = boundary?.let { track?.transitionAfter(it) }
        val finalProject = if (boundary != null && existing != null) {
            _state.value.project.apply(
                ProjectEdit.AddTransition(EditProject.MAIN_VIDEO_TRACK, boundary, existing.name, durationUs),
            )
        } else {
            _state.value.project
        }
        // One undo for the whole gesture, only when it actually changed something.
        if (base != null && base != finalProject) {
            undoStack.addLast(base)
            if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
            redoStack.clear()
        }
        setProject(finalProject)
        if (boundary != null && finalProject.mainVideoTrack?.transitionAfter(boundary) != null) {
            previewTransition(boundary)  // 剪映 松手播一遍
        } else {
            // Collapsed to 无: settle the removal via a warm reconcile, no play.
            viewModelScope.launch { reconcileLive() }
        }
    }

    // --- effect segments (特效段, 剪映 画面特效, avf ADR-0046 / demo ADR-0009) -----

    // Undo base for an in-flight 强度 drag (剪映 live_one_undo): snapshotted on the
    // first SetEffectIntensityLive, drained by SetEffectIntensityCommit so the whole
    // slider drag collapses into ONE undo entry. Null = no open gesture.
    private var effectSessionBase: EditProject? = null

    /** Drop a new Effect Segment at the playhead (default 3s, global scope) and
     *  select it. One undo + warm reconcile (structural — the span appears live). */
    private fun onAddEffect(effectName: String) {
        val def = EffectCatalog.def(effectName) ?: return
        val id = nextEffectId()
        val seg = EffectSegment(
            id = id,
            effectName = effectName,
            startUs = _state.value.playheadUs,
            durationUs = ProjectEdit.EFFECT_DEFAULT_US,
            intensity = def.defaultIntensity,
        )
        commit(_state.value.project.apply(ProjectEdit.AddEffect(seg)))
        // 剪映: picking from the catalogue DROPS the segment and CLOSES the catalogue
        // (activeTool = null); the just-added segment is selected, so the bottom bar
        // switches to its contextual ops (调节 / 替换) and the timeline shows its
        // selection frame — exactly like a freshly-added clip (demo ADR-0009).
        _state.update {
            it.copy(
                selectedEffectId = id,
                selectedClipId = null,
                selectedBoundaryId = null,
                activeTool = null,
            )
        }
    }

    /** Select an Effect Segment (mutually exclusive with clip / boundary). Like
     *  selecting a clip, this does NOT auto-open a panel — it swaps the bottom bar
     *  to the effect ops; any open panel closes. null clears the selection. */
    private fun onSelectEffect(id: String?) {
        _state.update {
            it.copy(
                selectedEffectId = id,
                selectedClipId = null,
                selectedBoundaryId = null,
                activeTool = if (id != null) null else it.activeTool,
            )
        }
    }

    /** Swap the selected Effect Segment's effect (换特效); 强度 resets to the new
     *  effect's default so a stale value never applies. One undo + warm reconcile. */
    private fun onSetEffect(effectName: String) {
        val id = _state.value.selectedEffectId ?: return
        val def = EffectCatalog.def(effectName) ?: return
        commit(_state.value.project.apply(ProjectEdit.SetEffect(id, effectName, def.defaultIntensity)))
    }

    private fun onDeleteEffect() {
        val id = _state.value.selectedEffectId ?: return
        commit(_state.value.project.apply(ProjectEdit.DeleteEffect(id)))
        _state.update { it.copy(selectedEffectId = null) }
    }

    /** 特效→复制: contiguous copy after the original, then select the copy (剪映:
     *  the duplicate becomes the working segment). One undo + reconcile. */
    private fun onDuplicateEffect() {
        val id = _state.value.selectedEffectId ?: return
        if (_state.value.project.findEffectSegment(id) == null) return
        val newId = nextEffectId()
        commit(_state.value.project.apply(ProjectEdit.DuplicateEffect(id, newId)))
        _state.update { it.copy(selectedEffectId = newId) }
    }

    /** 特效→分割: cut the selected segment at the playhead. No-op (no undo) if the
     *  playhead isn't strictly inside or a half would fall below the min length —
     *  applied project == current, so nothing is pushed. */
    private fun onSplitEffect() {
        val id = _state.value.selectedEffectId ?: return
        val cur = _state.value.project
        if (cur.findEffectSegment(id) == null) return
        val newId = nextEffectId()
        val next = cur.apply(ProjectEdit.SplitEffect(id, newId, _state.value.playheadUs))
        if (next == cur) return   // guard rejected the cut → no-op, no undo
        commit(next)
    }

    /** Live 强度 drag (剪映 跟手 + 边滑边生效): no undo, the engine's hot
     *  setEffectSpanParam streams the value straight to the running Compositor —
     *  zero reconcile (avf ADR-0046 / latency-and-hot-update). Lazily snapshots the
     *  pre-gesture project so the matching commit collapses the drag into one undo. */
    private fun onSetEffectIntensityLive(intensity: Float) {
        val id = _state.value.selectedEffectId ?: return
        val seg = _state.value.project.findEffectSegment(id) ?: return
        if (effectSessionBase == null) effectSessionBase = _state.value.project
        // Keep the model in sync (no undo, no rebuild) so the slider + a later
        // rebuild reproduce the value.
        setProject(_state.value.project.apply(ProjectEdit.SetEffectIntensity(id, intensity)))
        // 强度 热路径: push straight to native; fall back to a coalescing warm
        // reconcile only if the span isn't live yet.
        val pushed = engine.setEffectIntensityLive(id, seg.effectName, intensity)
        if (!pushed) scheduleLiveReconcile()
    }

    /** Commit a 强度 drag (slider released): collapse the gesture into ONE undo
     *  (base → final). The value is already live via the hot path — no rebuild. */
    private fun onSetEffectIntensityCommit(intensity: Float) {
        val id = _state.value.selectedEffectId ?: return
        val base = effectSessionBase ?: _state.value.project
        effectSessionBase = null
        val finalProject = _state.value.project.apply(ProjectEdit.SetEffectIntensity(id, intensity))
        if (base != finalProject) {
            undoStack.addLast(base)
            if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
            redoStack.clear()
        }
        setProject(finalProject)
    }

    /** Record an undo entry + set the project WITHOUT scheduling commit()'s debounced
     *  rebuild — the caller drives the reconcile (e.g. a one-shot preview) instead. */
    private fun pushUndoAndSet(newProject: EditProject) {
        undoStack.addLast(_state.value.project)
        if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
        redoStack.clear()
        setProject(newProject)
    }

    /**
     * 剪映: applying / adjusting a Transition immediately plays its window ONCE so
     * you see the blend. Mirrors the 文字→动画 entrance preview: a lightweight warm
     * reconcile, then play [T0 - D/2 - leadIn, T0 + D/2] and pause on the far side.
     * A removed / invalid boundary just reconciles + pauses.
     */
    private fun previewTransition(boundaryId: String?) {
        previewJob?.cancel()
        styleLiveJob?.cancel()
        previewJob = viewModelScope.launch {
            // The project already carries this transition (onSetTransition et al.
            // setProject BEFORE calling us), so we can resolve the window up front
            // and steer the reconcile to land where the preview starts.
            val track = _state.value.project.mainVideoTrack
            val tx = boundaryId?.let { id -> track?.transitionAfter(id) }
            val outClip = boundaryId?.let { id -> track?.clips?.firstOrNull { it.id == id } }
            if (tx == null || outClip == null) {
                reconcileLive()
                engine.pause()
                _state.update { it.copy(isPlaying = false) }
                return@launch
            }
            // T0 = the shared boundary; the window straddles it D/2 each side, plus a
            // short lead-in so the blend is already on-screen when play() starts.
            val t0 = outClip.timelineEndUs
            val half = tx.durationUs / 2
            val leadInUs = 100_000L
            val playFromUs = (t0 - half - leadInUs).coerceAtLeast(0L)
            val endUs = t0 + half
            // Land the warm rebuild (+ frozen-frame prewarm) DIRECTLY at the preview
            // start: set the playhead first so reconcile decodes/settles there, then
            // the confirming seek below is a no-op instead of a second cold seek.
            // Previously reconcile landed at the current playhead (the boundary) and
            // we then paid a fresh cold seek+decode back to playFromUs — that second
            // seek is what made the preview take "several seconds" to start, and when
            // it outran awaitSeekSettled's budget play() resumed from the stale
            // boundary position (past the window) so the animation was skipped.
            _state.update { it.copy(playheadUs = playFromUs) }
            reconcileLive()
            if (!engine.isPrepared) return@launch
            engine.seekMs(playFromUs / 1000L, interactive = false)
            guardPoll()
            awaitSeekSettled(playFromUs)
            _state.update { it.copy(isPlaying = true) }
            engine.play()
            delay((endUs - playFromUs) / 1000L)
            engine.pause()
            _state.update { it.copy(isPlaying = false, playheadUs = endUs) }
        }
    }

    private fun onTransformCommit(scale: Float, tx: Float, ty: Float, rot: Float) {
        val clip = selected() ?: return
        // Keep the dragged pose live regardless of mode: setClipTransform shows it
        // immediately (for a keyframed clip it momentarily drops the curve, but the
        // playhead sits on the anchor we're about to write, so the pose matches —
        // the following Reconcile re-installs the curve with no visible jump).
        engine.setClipTransform(clip.id, scale, tx, ty, rot)
        if (clip.hasKeyframes) {
            // 剪映 auto-keyframe: a transform change while animated writes/updates a
            // grouped Keyframe at the (grid-snapped) playhead, preserving the
            // current opacity. Committed via warm Reconcile (cheap re-param).
            val anchor = clip.keyframeAnchorAt(gridSnap(_state.value.playheadUs))
            val op = clip.evalAt(anchor).opacity
            val keys = upsertKeyframe(clip.keyframes, ClipKeyframe(anchor, scale, tx, ty, rot, op))
            AvfLog.info(TAG, "keyframe AUTO-WRITE(transform) clip=${clip.id} anchor=${anchor}us total=${keys.size}")
            commit(_state.value.project.apply(ProjectEdit.SetKeyframes(clip.id, keys)))
        } else {
            // Static transform: value is already live, persist without a rebuild.
            commitNoRebuild(_state.value.project.apply(ProjectEdit.SetTransform(clip.id, scale, tx, ty, rot)))
        }
    }

    // --- keyframes (剪映 关键帧, demo ADR-0004) ---------------------------

    private fun frameUs(): Long = 1_000_000L / _state.value.project.projectFps.coerceAtLeast(1)

    /** Snap an absolute timeline playhead DOWN to the composition frame grid —
     *  the frame native actually composites (see [onSelect]'s grid reasoning). */
    private fun gridSnap(playheadUs: Long): Long {
        val f = frameUs()
        return (playheadUs / f) * f
    }

    /** Index of the Keyframe sitting on the grid-snapped playhead (within half a
     *  frame), or null. Compared in timeline space so media/still both work. */
    private fun keyframeIndexAtPlayhead(clip: EditClip, playheadUs: Long): Int? {
        val f = frameUs()
        val g = gridSnap(playheadUs)
        val idx = clip.keyframes.indexOfFirst { k ->
            val t = clip.keyframeTimelineUs(k.atUs) ?: return@indexOfFirst false
            kotlin.math.abs(t - g) <= f / 2 + 1
        }
        return idx.takeIf { it >= 0 }
    }

    /** Replace any Keyframe at the same anchor, else insert; keep sorted. */
    private fun upsertKeyframe(list: List<ClipKeyframe>, k: ClipKeyframe): List<ClipKeyframe> {
        val tol = (frameUs() / 2 + 1)
        return (list.filterNot { kotlin.math.abs(it.atUs - k.atUs) <= tol } + k)
            .sortedBy { it.atUs }
    }

    private fun onToggleKeyframe() {
        val clip = selected() ?: run { _state.update { it.copy(message = "先选择片段") }; return }
        val ph = _state.value.playheadUs
        if (ph < clip.timelineStartUs || ph >= clip.timelineEndUs) {
            _state.update { it.copy(message = "把播放头移到该片段内再打关键帧") }
            return
        }
        val existing = keyframeIndexAtPlayhead(clip, ph)
        if (existing != null) {
            val keys = clip.keyframes.filterIndexed { i, _ -> i != existing }
            // Removing the last one returns to a static clip; pin the current pose
            // so the picture holds instead of snapping back to identity.
            val staticXf = if (keys.isEmpty())
                clip.evalAt(clip.keyframeAnchorAt(gridSnap(ph))) else null
            AvfLog.info(TAG, "keyframe DELETE clip=${clip.id} idx=$existing remaining=${keys.size} ph=${ph}us")
            commit(_state.value.project.apply(ProjectEdit.SetKeyframes(clip.id, keys, staticXf)))
        } else {
            val anchor = clip.keyframeAnchorAt(gridSnap(ph))
            val s = clip.evalAt(anchor)  // current pose (static fields if first KF)
            val keys = upsertKeyframe(
                clip.keyframes,
                ClipKeyframe(anchor, s.scale, s.translateX, s.translateY, s.rotationDeg, s.opacity),
            )
            AvfLog.info(TAG, "keyframe ADD clip=${clip.id} anchor=${anchor}us total=${keys.size} ph=${ph}us")
            commit(_state.value.project.apply(ProjectEdit.SetKeyframes(clip.id, keys)))
        }
    }

    private fun onClearKeyframes() {
        val clip = selected() ?: return
        if (!clip.hasKeyframes) return
        val staticXf = clip.evalAt(clip.keyframeAnchorAt(gridSnap(_state.value.playheadUs)))
        AvfLog.info(TAG, "keyframe CLEAR clip=${clip.id} was=${clip.keyframes.size}")
        commit(_state.value.project.apply(ProjectEdit.SetKeyframes(clip.id, emptyList(), staticXf)))
    }

    private fun onSetOpacity(opacity: Float) {
        val clip = selected() ?: return
        val op = opacity.coerceIn(0f, 1f)
        if (clip.hasKeyframes) {
            val anchor = clip.keyframeAnchorAt(gridSnap(_state.value.playheadUs))
            val s = clip.evalAt(anchor)
            val keys = upsertKeyframe(
                clip.keyframes,
                ClipKeyframe(anchor, s.scale, s.translateX, s.translateY, s.rotationDeg, op),
            )
            AvfLog.info(TAG, "keyframe AUTO-WRITE(opacity=$op) clip=${clip.id} anchor=${anchor}us total=${keys.size}")
            commit(_state.value.project.apply(ProjectEdit.SetKeyframes(clip.id, keys)))
        } else {
            AvfLog.info(TAG, "static opacity=$op clip=${clip.id}")
            commit(_state.value.project.apply(ProjectEdit.SetOpacity(clip.id, op)))
        }
    }

    private fun setProject(p: EditProject) {
        _state.update {
            it.copy(
                project = p,
                durationUs = p.durationUs,
                canUndo = undoStack.isNotEmpty(),
                canRedo = redoStack.isNotEmpty(),
                selectedClipId = it.selectedClipId?.takeIf { id -> p.findClip(id) != null },
                // Drop a Transition Boundary selection whose outgoing clip is gone.
                selectedBoundaryId = it.selectedBoundaryId?.takeIf { id -> p.findClip(id) != null },
                // Drop an Effect Segment selection whose segment is gone.
                selectedEffectId = it.selectedEffectId?.takeIf { id -> p.findEffectSegment(id) != null },
                playheadUs = it.playheadUs.coerceIn(0L, p.durationUs.coerceAtLeast(0L)),
            )
        }
    }

    // --- transport -------------------------------------------------------

    private fun onPlayPause() {
        if (!engine.isPrepared) return
        // A manual transport action overrides any in-flight anim preview so its
        // scheduled pause can't stop the user mid-playback.
        previewJob?.cancel()
        val st = _state.value
        if (st.isPlaying) {
            engine.pause()
            _state.update { it.copy(isPlaying = false) }
            return
        }
        // 剪映 behaviour: pressing play after reaching the end restarts from 0.
        // The native clock does NOT rewind on a post-EOS seek (tick_pts_ns stays
        // at end), so a plain seek(0)+play() resumes from the end and re-hits EOS.
        // Replay via the proven reset path: rebuild a fresh editor at 0, then play.
        val atEnd = st.durationUs > 0 && st.playheadUs >= st.durationUs - END_EPSILON_US
        AvfLog.info(TAG, "onPlayPause -> play atEnd=$atEnd playhead=${st.playheadUs} dur=${st.durationUs}")
        if (atEnd) {
            _state.update { it.copy(playheadUs = 0L) }
            viewModelScope.launch {
                rebuildNow()
                // A warm reconcile preserves the native playhead (the end), so
                // force the cursor back to 0 for replay before resuming.
                engine.seekMs(0L, interactive = false)
                engine.play()
                _state.update { it.copy(isPlaying = true) }
                scheduleFrame()
            }
            return
        }
        engine.play()
        _state.update { it.copy(isPlaying = true) }
        scheduleFrame()
    }

    private fun onSeek(toUs: Long, interactive: Boolean) {
        previewJob?.cancel()
        val clamped = toUs.coerceIn(0L, _state.value.durationUs.coerceAtLeast(0L))
        // 剪映 behaviour: scrubbing the timeline while playing pauses immediately.
        if (interactive && _state.value.isPlaying) {
            engine.pause()
            _state.update { it.copy(isPlaying = false) }
        }
        _state.update { it.copy(playheadUs = clamped) }
        if (!interactive) guardPoll()
        engine.seekMs(clamped / 1000L, interactive)
    }

    private fun onStep(frames: Int) {
        if (!engine.isPrepared) return
        engine.step(frames)
        val pos = engine.positionMs()
        if (pos >= 0) _state.update { it.copy(playheadUs = pos * 1000L) }
    }

    // --- export ----------------------------------------------------------

    private fun onExport() {
        if (!engine.isPrepared || _state.value.exporting) return
        engine.pause()
        _state.update { it.copy(isPlaying = false, exporting = true, exportProgress = 0f) }
        val dir = getApplication<Application>().getExternalFilesDir(null)
        val out = File(dir, "studio-export-${System.currentTimeMillis()}.mp4")
        val p = _state.value.project
        val ok = engine.startExport(out.absolutePath, p.projectWidth, p.projectHeight, p.projectFps)
        if (!ok) _state.update { it.copy(exporting = false, message = "导出启动失败") }
    }

    // --- rebuild plumbing ------------------------------------------------

    private fun scheduleRebuild() {
        rebuildJob?.cancel()
        rebuildJob = viewModelScope.launch {
            delay(REBUILD_DEBOUNCE_MS)
            rebuildNow()
        }
    }

    /** COALESCING warm reconcile for live drags (剪映 实时响应, low latency): unlike
     *  [scheduleRebuild]'s debounce (which only fires after the finger stops), this
     *  runs a reconcile IMMEDIATELY and, while it's running, marks any newer value
     *  dirty so it re-runs once the current pass finishes — no fixed throttle delay,
     *  so the effect tracks the finger at the fastest rate a warm reconcile allows
     *  and always lands on the latest value. Skips the [rebuildNow] spinner /
     *  isPlaying churn so the preview doesn't flicker. */
    private fun scheduleLiveReconcile() {
        liveReconcileDirty = true
        if (styleLiveJob?.isActive == true) return
        styleLiveJob = viewModelScope.launch {
            do {
                liveReconcileDirty = false
                reconcileLive()
            } while (liveReconcileDirty)
        }
    }

    private suspend fun reconcileLive() {
        if (!engine.hasSurface) return
        val st = _state.value
        if (st.project.isEmpty) return
        guardPoll()
        withContext(Dispatchers.Default) { engine.reconcile(st.project, st.playheadUs) }
    }

    private suspend fun rebuildNow() {
        if (!engine.hasSurface) return
        val st = _state.value
        if (st.project.isEmpty) {
            engine.release()
            return
        }
        _state.update { it.copy(isRebuilding = true) }
        AvfLog.info(TAG, "rebuildNow start playhead=${st.playheadUs}")
        guardPoll()
        // Timeline Reconcile (ADR-0002 demo): warm-apply the committed edit in
        // place when an editor is live (keeps surface / EGL / playhead), falling
        // back to a full release+rebuild for cold start / empty / failure.
        val t0 = SystemClock.uptimeMillis()
        val ok = withContext(Dispatchers.Default) { engine.reconcile(st.project, st.playheadUs) }
        val elapsed = SystemClock.uptimeMillis() - t0
        AvfLog.info(TAG, "[txt] rebuildNow done ok=$ok reconcileMs=$elapsed tracks=${st.project.tracks.size} clips=${st.project.allClips.size}")
        // Clear the spinner as soon as the rebuild settles: prepare() has already
        // presented the new editor's first frame to the surface by the time it
        // returns ok, so there is no black-frame gap. We must NOT wait for the
        // native onFirstFrame callback here — back-to-back rebuilds (e.g. surface
        // + import commit) release the previous editor before its posted
        // first-frame callback runs, so that callback can be lost and the spinner
        // would hang forever. onFirstFrame still arrives later to refresh duration.
        _state.update {
            it.copy(
                isRebuilding = false,
                isPlaying = false,
                message = if (ok) it.message else "预览重建失败",
            )
        }
    }

    // Advance the playhead one vsync via wall-clock extrapolation from the last
    // native sample; re-sync to engine.positionMs() only every POLL_MS or when the
    // extrapolation drifts past RESYNC_US (seek / stall / EOS). Returns false to
    // stop the frame loop (playback ended / paused). Runs on the main thread
    // (Choreographer), same thread the old poll used, so the engine calls and
    // _state writes are unchanged in threading.
    private fun tickPlayhead(frameNanos: Long): Boolean {
        if (!_state.value.isPlaying || !engine.isPrepared) { playBaseUs = -1L; return false }
        // Just seeked: skip a few frames (stale native reads), keep ticking.
        if (SystemClock.uptimeMillis() < pollGuardUntilMs) { playBaseUs = -1L; return true }

        var us = if (playBaseUs >= 0L) playBaseUs + (frameNanos - playBaseNanos) / 1000L else -1L
        val nowMs = SystemClock.uptimeMillis()
        if (playBaseUs < 0L || nowMs - lastResyncMs >= POLL_MS) {
            val pos = engine.positionMs()
            if (pos >= 0) {
                val nativeUs = pos * 1000L
                // Re-base on (re)start or when free-running has drifted; otherwise
                // trust the smooth extrapolation so playback stays vsync-fluid.
                if (playBaseUs < 0L || kotlin.math.abs(nativeUs - us) > RESYNC_US) {
                    playBaseUs = nativeUs; playBaseNanos = frameNanos; us = nativeUs
                }
                lastResyncMs = nowMs
            }
            if (playBaseUs < 0L) return true  // native not ready yet; retry next frame
        }

        val st = _state.value
        if (st.durationUs > 0 && us >= st.durationUs) {
            AvfLog.info(TAG, "clock reached end us=$us dur=${st.durationUs} -> pause")
            // Pause native too (see onEos): keep tl_playing in sync so a later
            // scrub-back doesn't silently resume playback/audio.
            engine.pause()
            _state.update { it.copy(playheadUs = it.durationUs, isPlaying = false) }
            playBaseUs = -1L
            return false
        }
        // Monotonic within a play run: a late re-base to a native pos slightly
        // behind the extrapolation holds (never jumps backward) until it catches up.
        if (us > st.playheadUs) _state.update { it.copy(playheadUs = us) }
        return true
    }

    private fun selected(): EditClip? = _state.value.selectedClip
    private fun nextClipId(): String = "clip-${clipSeq++}"
    private var effectSeq = 0
    private fun nextEffectId(): String = "fx-${effectSeq++}"

    override fun onCleared() {
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        engine.release()
        super.onCleared()
    }

    // Noto Sans SC Medium covers Latin+CJK in one face; the single-font shaper
    // (no v1 fallback cascade, ADR-0036) then renders 中文 without tofu.
    private fun loadFontOrNull(app: Application): ByteArray? = try {
        app.assets.open("fonts/NotoSansSC-Medium.ttf").use { it.readBytes() }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val REBUILD_DEBOUNCE_MS = 120L
        private const val POLL_MS = 200L        // native re-sync cadence (not the UI tick)
        private const val RESYNC_US = 50_000L   // snap to native only past this drift
        private const val MAX_HISTORY = 50
        private const val TAG = "StudioVM"
        private const val DEFAULT_TEXT_US = 3_000_000L
        private const val DEFAULT_FREEZE_US = 3_000_000L
        private const val DEFAULT_IMAGE_US = 3_000_000L
        /** 画中画 (ADR-0006) default Layout transform scale: a new overlay clip
         *  spawns centered at half size over the full-canvas aspect-fit. */
        private const val OVERLAY_DEFAULT_SCALE = 0.5f
        private const val END_EPSILON_US = 200_000L
        const val MIN_PPS = 20f
        const val MAX_PPS = 320f
    }
}
