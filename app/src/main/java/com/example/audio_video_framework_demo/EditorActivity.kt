package com.example.audio_video_framework_demo

import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.audio_video_framework_demo.shared.LogSinkInstaller
import com.example.audio_video_framework_demo.shared.MediaSourcePicker
import java.io.File

/**
 * Editor preview demo screen — unified timeline API (ADR-0004).
 *
 * Owns one [NativeEditor] instance + its own SurfaceView. The clip source is
 * resolved as: SAF-picked fd ("/proc/self/fd/<N>") first, else the EditText
 * path.
 *
 * The five timeline verbs map 1:1 to buttons / gestures:
 *   - Prepare  : build the lean graph + show the first frame (paused).
 *   - Play/Pause: clock-paced play; pause holds the current frame (instant resume).
 *   - seek     : drag the bar — frame-accurate while paused, auto-resume while playing.
 *   - step ±1  : frame buttons, enabled only while paused (step is paused-only).
 *
 * To switch source / effect, tap Stop and Prepare again.
 */
class EditorActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var surfaceView:    SurfaceView
    private lateinit var uriInput:       EditText
    private lateinit var pickedText:     TextView
    private lateinit var statusText:     TextView
    private lateinit var btnBrowse:      Button
    private lateinit var btnPrepare:     Button
    private lateinit var btnPlayPause:   Button
    private lateinit var btnStop:        Button
    private lateinit var effectSpinner:  Spinner
    private lateinit var scrubBar:       SeekBar
    private lateinit var btnPrevFrame:   Button
    private lateinit var btnNextFrame:   Button
    private lateinit var freezeDurInput: EditText
    private lateinit var reverseIdxInput: EditText
    private lateinit var btnFreeze:      Button
    private lateinit var textInput:      EditText
    private lateinit var btnText:        Button
    private lateinit var textAnimSpinner: Spinner
    private lateinit var textPerGlyphSpinner: Spinner
    private lateinit var textStyleSpinner: Spinner
    private lateinit var textAlignSpinner: Spinner
    private lateinit var lineSpacingBar:  SeekBar
    // Text Clip overlay (ADR-0036): set by 加字幕; consumed by preparePreview to
    // register the bundled font + add a Text Clip on a top track before prepare.
    private var pendingTextOverlay: String? = null
    // Text Clip entrance-animation preset index (TEXT_ANIMS), captured by 加字幕
    // and staged as timeline-relative Keyframes onto the Text Clip (ADR-0033/0036).
    private var pendingTextAnim: Int = 0
    // Text Clip per-glyph (逐字) animation preset index (PER_GLYPH_ANIMS, issue
    // 0038). Disjoint from pendingTextAnim — staged via stageTextAnim into the
    // clip's TextAnim curves; the Text Pass phase-shifts each glyph's local time.
    private var pendingTextPerGlyph: Int = 0
    // Text Clip styling (描边/阴影/背景/对齐/行距, ADR-0036/0037), captured by 加字幕
    // and applied to the Text Clip's TextSpec; null = plain fill.
    private var pendingTextStyle: TextStyle? = null
    private var pendingTextFill: Long = 0xFFFFFFFFL
    private lateinit var btnReverse:     Button
    private lateinit var btnKeyframe:    Button
    private lateinit var kfChannelSpinner: Spinner
    private lateinit var kfTimeInput:    EditText
    private lateinit var kfValInput:     EditText
    // Sentinel for `selectedClipIndexOrNull()`: apply to ALL pending clips.
    private val ALL_CLIPS = -1
    private lateinit var clipInInput:    EditText
    private lateinit var clipOutInput:   EditText
    private lateinit var clipGapInput:   EditText
    private lateinit var clipTrackInput:   EditText
    private lateinit var clipGainInput:    EditText
    private lateinit var clipOpacityInput: EditText
    private lateinit var clipSpeedInput:   EditText
    private lateinit var clipPitchFollowCheck: CheckBox
    private lateinit var btnAddClip:       Button
    private lateinit var clipDstRectInput: EditText
    private lateinit var clipsText:      TextView
    private lateinit var clipFxStartInput:  EditText
    private lateinit var clipFxEndInput:    EditText
    private lateinit var clipFxTargetInput: EditText
    private lateinit var btnAddFx:          Button
    private lateinit var fxText:            TextView
    private lateinit var txnKindSpinner:    Spinner
    private lateinit var txnTrackInput:     EditText
    private lateinit var txnAfterInput:     EditText
    private lateinit var txnDurInput:       EditText
    private lateinit var btnAddTxn:         Button
    private lateinit var txnText:           TextView
    private lateinit var expWInput:         EditText
    private lateinit var expHInput:         EditText
    private lateinit var expFpsInput:       EditText
    private lateinit var expCodecInput:     EditText
    private lateinit var btnExport:         Button

    private lateinit var picker: MediaSourcePicker

    // One pending clip appended via "Add clip". Times are microseconds; gain
    // is linear (1.0 = unity); opacity is in [0, 1] (1.0 = fully opaque). The
    // [trackId] groups clips into tracks for the Mixer (0014) and Compositor
    // (0013) fan-outs: clips with the same id must not overlap, clips with
    // different ids may overlap and are summed (audio) / composited z-order
    // (video — later track on top).
    private data class ClipSpec(
        val source: String,
        val trackId: String,
        val sourceInUs: Long,
        val sourceOutUs: Long,
        val timelineStartUs: Long,
        val gain: Float,
        val opacity: Float,
        val effect: String,
        val label: String,
        // Per-clip destination rect (issue 0024), normalised [0..1] with
        // top-left origin. {0,0,1,1} = full screen (default, identical to
        // pre-0024 demo behaviour). Configurable via the dst-rect text field.
        val dstX: Float = 0.0f,
        val dstY: Float = 0.0f,
        val dstW: Float = 1.0f,
        val dstH: Float = 1.0f,
        // Per-clip Speed (ADR-0017). 1.0 = unchanged; the clip's timeline length
        // is (out-in)/speed. Clamped to [0.1, 10] by the core at prepare.
        val speed: Double = 1.0,
        // Per-clip Pitch Follow (声音变调, ADR-0017 / M1-03). false = pitch
        // preserved across Speed (default); true = pitch tracks Speed. Does not
        // affect timeline duration, so trackEndUs ripple is unchanged.
        val pitchFollow: Boolean = false,
        // Freeze frame (定格, ADR-0032). > 0 makes this a Freeze clip: it holds
        // the frame at [sourceInUs] for this many µs; [sourceOutUs] / [speed]
        // are ignored. 0 (default) = an ordinary clip. Produced by onFreeze().
        val freezeDurationUs: Long = 0L,
        // Reverse (倒放, ADR-0031). true plays this clip's span backwards via a
        // reversed rendition; materializeReversals() must finish before prepare.
        val reversed: Boolean = false,
        // Keyframe demo (关键帧, ADR-0033/0034). User-placed Keyframes as
        // (channel, source-time µs, value) triples; staged onto the clip's
        // Property Curves at prepare. Channel is a NativeEditor.CHANNEL_* ordinal
        // (Opacity / Scale / TranslateX / TranslateY / Rotation). Empty = static
        // values. ≥2 entries ON ONE CHANNEL animate it; 1 is a constant.
        val keyframes: List<Triple<Int, Long, Float>> = emptyList(),
    )
    private val pendingClips = mutableListOf<ClipSpec>()

    // One pending Effect Track span (issues 0017 / 0018): [effect] re-
    // processes the timeline picture while the playhead is in [startMs,
    // endMs). [targetTrackId] selects the Scope (ADR-0010): empty = global
    // (re-process the WHOLE composite); non-empty = track:<id> (re-process
    // ONLY that media track's picture, before it is composited).
    private data class EffectSpanSpec(
        val effect: String,
        val startMs: Long,
        val endMs: Long,
        val targetTrackId: String,
    )
    private val pendingSpans = mutableListOf<EffectSpanSpec>()

    // One pending boundary Transition (ADR-0029): a dissolve straddling the
    // boundary between the clip at [afterIndex] (outgoing) and the next clip on
    // [trackId]. The two clips must abut on that track; [durMs] is the window
    // width (D/2 each side). No ripple — total timeline length is unchanged.
    private data class TransitionSpec(
        val trackId: String,
        val afterIndex: Int,
        val durMs: Long,
        val name: String,
    )
    private val pendingTransitions = mutableListOf<TransitionSpec>()
    // Transition Definition names from the C++ catalogue (ADR-0030); the spinner
    // lists exactly these, so adding a definition surfaces it with no UI change.
    private val transitionNames: List<String> =
        NativeEditor.availableTransitions().toList()
    // Running end of the timeline PER TRACK (us): the next clip on a track lands
    // after this track's previous clip (+gap), so different tracks accumulate
    // independently and clips on different tracks naturally start at the same
    // timeline-time when both gaps are 0 — that's the multi-track mix path.
    private val trackEndUs = mutableMapOf<String, Long>()

    private var editor: NativeEditor? = null
    private var effectNames: List<String> = emptyList()
    private var surfaceReady = false
    private var lastEffect:   String? = null
    // Last surface dimensions seen in surfaceChanged, so we only re-present the
    // paused preview when the size actually changes (not on every layout pass).
    private var lastSurfaceW = -1
    private var lastSurfaceH = -1

    private var prepared    = false
    private var playing     = false
    private var exporting   = false
    // Reverse (倒放, ADR-0031). A transient editor that materializes reversed
    // renditions before prepare; kept alive across the async job and released in
    // onReverseDone. `reversing` gates the controls while it runs.
    private var reverseEditor: NativeEditor? = null
    private var reversing   = false
    private var durationMs   = 0L
    // True while the user's finger owns the seek bar, so the position ticker
    // doesn't fight the drag.
    private var userSeeking = false

    private val mainHandler = Handler(Looper.getMainLooper())

    // Polls editor.positionMs() while prepared so the bar tracks the playhead.
    // position() returns the worker's last-applied frame (stable while paused,
    // advancing while playing), so polling is safe in both states; we only skip
    // updating the bar while the user is dragging it.
    private val progressTickMs = 200L
    private val progressTick: Runnable = object : Runnable {
        override fun run() {
            val e = editor
            if (e != null && !userSeeking && durationMs > 0) {
                val pos = e.positionUs()
                if (pos >= 0) scrubBar.progress = msToBar(pos / 1000L)
            }
            mainHandler.postDelayed(this, progressTickMs)
        }
    }
    private fun startProgressTicker() {
        mainHandler.removeCallbacks(progressTick)
        mainHandler.postDelayed(progressTick, progressTickMs)
    }
    private fun stopProgressTicker() {
        mainHandler.removeCallbacks(progressTick)
    }

    // Debounced re-present of the paused preview. A surface size change must
    // redraw the held frame onto the new surface (see surfaceChanged), but
    // layout settles in bursts (first-frame UI updates, keyboard show/hide), so
    // we coalesce a burst into a single seek after the size stabilises instead
    // of redrawing on every intermediate pass.
    private val repaintDebounceMs = 120L
    private val repaintPreview = Runnable {
        val e = editor ?: return@Runnable
        if (prepared && !playing) e.seek(e.positionUs().coerceAtLeast(0L))
    }

    // A discrete TAP on the SeekBar often fires only onProgressChanged (no
    // onStartTrackingTouch/onStopTrackingTouch), so the committed (interactive=
    // false) landing would never run for taps. Debounce a committed seek after
    // interactive seeks go quiet: ~130ms after the last drag/tap event we
    // re-issue the same position with interactive=false, which waits for the
    // exact decode and presents it directly — no proxy→exact jump on settle.
    private val commitSeekDebounceMs = 130L
    private val commitSeek = Runnable {
        val e = editor ?: return@Runnable
        if (prepared && !playing) e.seek(barToMs(scrubBar.progress) * 1000, interactive = false)
    }

    // Distinguish a TAP from a DRAG. A tap should NOT show a coarse proxy at all:
    // it routes straight to a committed seek (hold the current frame, wait for
    // the exact decode, present it once) so there is no proxy→exact jump. Only a
    // sustained drag (touch held longer than this threshold) starts emitting
    // proxy-immediate interactive seeks for smooth scrubbing.
    private val dragProxyThresholdMs = 80L
    private var gestureStartMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_editor)

        surfaceView   = findViewById(R.id.video_surface)
        uriInput      = findViewById(R.id.uri_input)
        pickedText    = findViewById(R.id.picked_text)
        statusText    = findViewById(R.id.status_text)
        btnBrowse     = findViewById(R.id.btn_browse)
        btnPrepare    = findViewById(R.id.btn_preview)
        btnPlayPause  = findViewById(R.id.btn_pause)
        btnStop       = findViewById(R.id.btn_stop)
        effectSpinner = findViewById(R.id.effect_spinner)
        scrubBar      = findViewById(R.id.scrub_bar)
        btnPrevFrame  = findViewById(R.id.btn_prev_frame)
        btnNextFrame  = findViewById(R.id.btn_next_frame)
        freezeDurInput = findViewById(R.id.freeze_dur)
        reverseIdxInput = findViewById(R.id.reverse_idx)
        btnFreeze     = findViewById(R.id.btn_freeze)
        textInput     = findViewById(R.id.text_input)
        btnText       = findViewById(R.id.btn_text)
        textAnimSpinner = findViewById(R.id.text_anim)
        textAnimSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item,
            TEXT_ANIMS.map { it.first })
        textPerGlyphSpinner = findViewById(R.id.text_per_glyph)
        textPerGlyphSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item,
            PER_GLYPH_ANIMS.map { it.first })
        textStyleSpinner = findViewById(R.id.text_style)
        textStyleSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item,
            TEXT_STYLES.map { it.name })
        textAlignSpinner = findViewById(R.id.text_align)
        textAlignSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item,
            arrayOf("左 L", "中 C", "右 R"))
        lineSpacingBar = findViewById(R.id.text_line_spacing)
        btnReverse    = findViewById(R.id.btn_reverse)
        btnKeyframe   = findViewById(R.id.btn_keyframe)
        kfChannelSpinner = findViewById(R.id.kf_channel)
        kfChannelSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item,
            arrayOf("opacity", "scale", "tx", "ty", "rot"))
        kfTimeInput   = findViewById(R.id.kf_time)
        kfValInput    = findViewById(R.id.kf_val)
        clipInInput      = findViewById(R.id.clip_in)
        clipOutInput     = findViewById(R.id.clip_out)
        clipGapInput     = findViewById(R.id.clip_gap)
        clipTrackInput   = findViewById(R.id.clip_track)
        clipGainInput    = findViewById(R.id.clip_gain)
        clipOpacityInput = findViewById(R.id.clip_opacity)
        clipSpeedInput   = findViewById(R.id.clip_speed)
        clipPitchFollowCheck = findViewById(R.id.clip_pitch_follow)
        btnAddClip        = findViewById(R.id.btn_add_clip)
        clipDstRectInput  = findViewById(R.id.clip_dst_rect)
        clipsText         = findViewById(R.id.clips_text)
        clipFxStartInput  = findViewById(R.id.clip_fx_start)
        clipFxEndInput    = findViewById(R.id.clip_fx_end)
        clipFxTargetInput = findViewById(R.id.clip_fx_target)
        btnAddFx          = findViewById(R.id.btn_add_fx)
        fxText            = findViewById(R.id.fx_text)
        txnKindSpinner    = findViewById(R.id.txn_kind_spinner)
        txnTrackInput     = findViewById(R.id.txn_track)
        txnAfterInput     = findViewById(R.id.txn_after)
        txnDurInput       = findViewById(R.id.txn_dur)
        btnAddTxn         = findViewById(R.id.btn_add_txn)
        txnText           = findViewById(R.id.txn_text)
        txnKindSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item,
            transitionNames)
        expWInput         = findViewById(R.id.exp_w)
        expHInput         = findViewById(R.id.exp_h)
        expFpsInput       = findViewById(R.id.exp_fps)
        expCodecInput     = findViewById(R.id.exp_codec)
        btnExport         = findViewById(R.id.btn_export)

        LogSinkInstaller.install(this)?.let { statusText.text = "log: $it" }

        picker = MediaSourcePicker(this).apply {
            callback = object : MediaSourcePicker.Callback {
                override fun onPicked(displayName: String, fd: Int) {
                    val real = picker.realFilePath
                    pickedText.text = if (real != null)
                        "picked: $displayName\n$real"
                    else
                        "picked: $displayName  (fd=$fd · no real path)"
                    pickedText.visibility = View.VISIBLE
                    statusText.text = "picked $displayName · tap Prepare"
                }
            }
        }

        // Effects come from the native side so this picker stays in sync
        // with the GL sink's built-in shaders without recompiling Kotlin.
        // On non-Android hosts the list is empty; we seed "passthrough"
        // so the spinner still has a usable entry.
        effectNames = NativeEditor.availableEffects().toList()
            .ifEmpty { listOf("passthrough") }
        effectSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, effectNames)

        surfaceView.holder.addCallback(this)

        btnBrowse   .setOnClickListener { picker.launchBrowse() }
        btnAddClip  .setOnClickListener { onAddClip() }
        btnAddClip  .setOnLongClickListener {
            if (editor != null) { toast("tap Stop first"); return@setOnLongClickListener true }
            pendingClips.clear()
            trackEndUs.clear()
            refreshClipsText()
            updateControls()   // Reverse button greys out on an empty list.
            statusText.text = "cleared clip list"
            true
        }
        btnAddFx    .setOnClickListener { onAddFxSpan() }
        btnAddFx    .setOnLongClickListener {
            if (editor != null) { toast("tap Stop first"); return@setOnLongClickListener true }
            pendingSpans.clear()
            refreshFxText()
            statusText.text = "cleared fx spans"
            true
        }
        btnAddTxn   .setOnClickListener { onAddTransition() }
        btnAddTxn   .setOnLongClickListener {
            if (editor != null) { toast("tap Stop first"); return@setOnLongClickListener true }
            pendingTransitions.clear()
            refreshTxnText()
            statusText.text = "cleared transitions"
            true
        }
        btnPrepare  .setOnClickListener { onPrepare() }
        btnPlayPause.setOnClickListener { onPlayPause() }
        btnExport   .setOnClickListener { onExport() }
        btnStop     .setOnClickListener {
            releaseEditor()
            picker.closeCurrent()
            pickedText.visibility = View.GONE
            statusText.text = "stopped"
        }

        // Frame step (issue 0007): paused-only. step(±1) lands on exact
        // adjacent frames via the TrackSource neighbour primitives.
        btnPrevFrame.setOnClickListener { stepFrame(-1) }
        btnNextFrame.setOnClickListener { stepFrame(+1) }

        // One-tap Freeze (定格, ADR-0032): paused-only, like frame step.
        btnFreeze.setOnClickListener { onFreeze() }

        // Text Clip overlay (花字/字幕, ADR-0036): stash the typed text and
        // (re)prepare; preparePreview registers the bundled font + adds a Text
        // Clip on a top track. Long-press clears the overlay.
        btnText.setOnClickListener { onAddText() }
        btnText.setOnLongClickListener {
            pendingTextOverlay = null
            statusText.text = "text overlay cleared"
            true
        }

        // Reverse (倒放, ADR-0031): marks every pending clip reversed, then
        // materializes the reversed renditions (async) and auto-prepares when
        // done. Pre-prepare (it builds its own transient editor).
        btnReverse.setOnClickListener { onReverse() }
        btnKeyframe.setOnClickListener { onKeyframe() }
        btnKeyframe.setOnLongClickListener { onClearKeyframes(); true }

        // Drag the bar to seek. ADR-0013 / issue 0026: seek() is non-blocking
        // and convergent — every drag event issues one seek; the C++ side
        // shows a Proxy Frame instantly and converges to the exact decoded
        // frame in place when the late decode lands. No client-side throttle
        // (proxy lookup is cheap; vsync is the limiter), no scrub vs precise
        // mode flag (one seek API).
        scrubBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(sb: SeekBar) {
                userSeeking = true
                gestureStartMs = SystemClock.uptimeMillis()
            }
            override fun onStopTrackingTouch(sb: SeekBar)  {
                userSeeking = false
                val e = editor ?: return
                val ms = barToMs(sb.progress)
                // Tap or drag release: commit now (hold current frame, wait for the
                // exact decode, present it once) and cancel the pending debounce.
                mainHandler.removeCallbacks(commitSeek)
                e.seek(ms * 1000L, interactive = false)
                statusText.text = "seek ${ms}ms / ${durationMs}ms"
            }
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val e = editor ?: return
                val ms = barToMs(progress)
                // Only a SUSTAINED drag emits proxy-immediate interactive seeks.
                // The first ~80ms of a gesture (i.e. a tap, or the very start of a
                // drag) shows no proxy — it stays on the current frame and lands
                // via the committed seek, avoiding the proxy→exact jump on taps.
                val dragging = userSeeking &&
                    (SystemClock.uptimeMillis() - gestureStartMs) >= dragProxyThresholdMs
                if (dragging) {
                    e.seek(ms * 1000L, interactive = true)
                }
                // Debounced committed landing: covers taps (incl. those that skip
                // onStopTrackingTouch) and the end of a slow/paused drag.
                mainHandler.removeCallbacks(commitSeek)
                mainHandler.postDelayed(commitSeek, commitSeekDebounceMs)
                statusText.text = "scrub ${ms}ms / ${durationMs}ms"
            }
        })

        updateControls()
        picker.requestRuntimePermissionsIfNeeded()
    }

    // --- bar <-> ms mapping -----------------------------------------------

    private fun barToMs(progress: Int): Long =
        if (durationMs <= 0) progress.toLong()
        else (progress.toLong() * durationMs) / scrubBar.max

    private fun msToBar(ms: Long): Int =
        if (durationMs <= 0) ms.toInt()
        else ((ms.coerceIn(0, durationMs) * scrubBar.max) / durationMs).toInt()

    // Enable/label the controls for the current {prepared, playing} state.
    // Frame stepping is paused-only (native step() rejects while playing), so
    // the frame buttons are disabled during playback (issue 0007 / 0009 Q9).
    private fun updateControls() {
        btnPlayPause.isEnabled = prepared && !exporting
        btnPlayPause.text      = if (playing) "Pause" else "Play"
        scrubBar.isEnabled     = prepared && !exporting
        btnPrevFrame.isEnabled = prepared && !playing && !exporting
        btnNextFrame.isEnabled = prepared && !playing && !exporting
        // Freeze splits the clip under the paused playhead, so it needs the same
        // prepared + paused state as frame stepping.
        btnFreeze.isEnabled    = prepared && !playing && !exporting
        // Text overlay (ADR-0036) rebuilds + re-prepares the timeline, so allow it
        // whenever a (re)prepare is allowed and we are not mid-export/reverse.
        btnText.isEnabled      = !exporting && !reversing
        // Export needs a prepared editor (it reuses its clip list) but tears the
        // preview down, so it's disabled while playing and while a job runs.
        btnExport.isEnabled    = prepared && !playing && !exporting
        btnPrepare.isEnabled   = !exporting && !reversing
        btnStop.isEnabled      = !exporting
        // Reverse sets up renditions BEFORE prepare from the pending clip list,
        // so it needs a not-yet-prepared editor and at least one pending clip.
        btnReverse.isEnabled   = editor == null && !exporting && !reversing &&
            pendingClips.isNotEmpty()
        // Keyframe toggle edits the pending clip list (consumed at Prepare), so
        // like Reverse it needs a not-yet-prepared editor and pending clips.
        btnKeyframe.isEnabled  = editor == null && !exporting && !reversing &&
            pendingClips.isNotEmpty()
        if (!prepared) scrubBar.progress = 0
    }

    // --- timeline verbs ----------------------------------------------------

    private fun resolveSource(): String? {
        if (!surfaceReady) { toast("waiting for surface…"); return null }
        picker.sourcePath?.let { return it }
        val uri = uriInput.text.toString().trim()
        if (uri.isEmpty()) { toast("uri is empty"); return null }
        return uri
    }

    private fun selectedEffect(): String {
        val selected = effectSpinner.selectedItemPosition
            .coerceIn(0, effectNames.size - 1)
        return effectNames[selected]
    }

    private fun parseMs(field: EditText, default: Long): Long {
        val t = field.text.toString().trim()
        return if (t.isEmpty()) default else t.toLongOrNull() ?: default
    }

    // Default destination rect for a clip added with the rect field left blank,
    // keyed off the clip's ordinal. Returns {x, y, w, h} normalised to [0..1].
    // Clip 0 fills the screen (background); later clips become corner / centre
    // PIP windows that DON'T fully cover the earlier ones, so a tester can add
    // clips with every field empty and still see each one in the composite.
    private fun defaultClipRect(index: Int): FloatArray = when (index) {
        0    -> floatArrayOf(0.0f, 0.0f, 1.0f, 1.0f)   // full-screen background
        1    -> floatArrayOf(0.5f, 0.0f, 0.5f, 0.5f)   // top-right quadrant
        2    -> floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)   // bottom-right quadrant
        3    -> floatArrayOf(0.0f, 0.5f, 0.5f, 0.5f)   // bottom-left quadrant
        else -> {                                        // 4+ → staggered windows
            val step = (index - 4).coerceAtMost(5)
            val off  = 0.08f * step
            floatArrayOf(0.18f + off, 0.18f + off, 0.32f, 0.32f)
        }
    }

    // Append the current source (trimmed by the in/out/gap fields, mixed by the
    // track/gain fields) to the pending timeline. Clips are placed PER TRACK:
    // the new clip starts after the same track's previous clip + gap. Different
    // tracks accumulate independently — set track=A on clip1 and track=B on
    // clip2 with gap=0 on both and they BOTH start at timeline 0 (overlapping
    // mix), exactly the issue-0014 acceptance scenario.
    private fun onAddClip() {
        if (editor != null) { toast("tap Stop first to edit the clip list"); return }
        val source = resolveSource() ?: return
        val effect = selectedEffect()

        val inUs   = parseMs(clipInInput, 0L) * 1000L
        val outMs  = parseMs(clipOutInput, -1L)
        val outUs  = if (outMs < 0) -1L else outMs * 1000L
        if (outUs in 0..inUs) { toast("out must be > in (ms)"); return }
        val gapUs  = (parseMs(clipGapInput, 0L).coerceAtLeast(0L)) * 1000L

        // Default-friendly placement: with the track field blank, each "Add
        // clip" lands on its OWN track (track-0, track-1, …) keyed off the clip
        // ordinal. That lets a tester hammer "Add clip" with every field empty
        // and still get distinct clips — instead of a same-track collision that
        // would reject the second blank add for a missing out-point.
        val autoIndex  = pendingClips.size
        val trackTyped = clipTrackInput.text.toString().trim()
        val trackId    = if (trackTyped.isNotEmpty()) trackTyped else "track-$autoIndex"
        // gain% / opacity% are percent integers (100 = unity / fully opaque).
        // Empty / unparsable falls back to 100 so the fields can be left blank
        // for the common case (single-track, full mix, opaque video).
        val gainPct    = parseMs(clipGainInput,    100L).coerceAtLeast(0L)
        val gain       = (gainPct    / 100.0f).coerceAtLeast(0.0f)
        val opacityPct = parseMs(clipOpacityInput, 100L).coerceIn(0L, 100L)
        val opacity    = opacityPct / 100.0f
        // Per-clip Speed (ADR-0017): a decimal multiplier (e.g. 0.5, 2.0). Blank
        // / unparsable = 1.0. The core clamps to [0.1, 10] at prepare.
        val speed      = clipSpeedInput.text.toString().trim().toDoubleOrNull()
            ?.takeIf { it > 0.0 } ?: 1.0
        // Pitch Follow (声音变调, M1-03): off (default) preserves pitch; on makes
        // pitch track Speed. Orthogonal to the speed magnitude above.
        val pitchFollow = clipPitchFollowCheck.isChecked

        // Multi-clip on the SAME track needs an explicit out-point. A single
        // whole-source clip on its own track can still omit it (the first added
        // clip on a fresh track may use -1 as long as it stays alone).
        val priorOnTrack = pendingClips.count { it.trackId == trackId }
        if (priorOnTrack > 0 && outUs < 0) {
            toast("track '$trackId' already has a clip — out ms required"); return
        }

        val startUs = (trackEndUs[trackId] ?: 0L) + gapUs
        // Timeline length is the trimmed source remapped through Speed (ADR-0017):
        // (out-in)/speed. Advancing trackEndUs by the SPED length is the
        // app-side ripple that keeps the next clip butted up after this one.
        val durUs   = if (outUs < 0) 0L else ((outUs - inUs) / speed).toLong()
        trackEndUs[trackId] = startUs + durUs

        // Parse the dst-rect text "x,y,w,h" (issue 0024). Out-of-range values
        // are silently clamped by the Compositor; we only reject completely
        // malformed input here so a typo doesn't prepare a black clip silently.
        // Blank rect → tiled PIP default (NOT full-screen): otherwise every new
        // clip would completely cover the previous one and the test composite
        // would look like a single video. Typed "x,y,w,h" still overrides it.
        val defRect = defaultClipRect(autoIndex)
        var dstX = defRect[0]; var dstY = defRect[1]
        var dstW = defRect[2]; var dstH = defRect[3]
        val rectText = clipDstRectInput.text.toString().trim()
        if (rectText.isNotEmpty()) {
            val parts = rectText.split(",", " ").filter { it.isNotEmpty() }
            val nums  = parts.mapNotNull { it.toFloatOrNull() }
            if (nums.size != 4) {
                toast("dst rect needs exactly 4 numbers (x,y,w,h)"); return
            }
            dstX = nums[0]; dstY = nums[1]; dstW = nums[2]; dstH = nums[3]
            if (dstW <= 0.0f || dstH <= 0.0f) {
                toast("dst rect w/h must be > 0"); return
            }
        }

        val name = source.substringAfterLast('/')
        val tagTrack   = if (trackId.isEmpty())   "" else " trk=$trackId"
        val tagGain    = if (gainPct    == 100L)  "" else " g=${gainPct}%"
        val tagOpacity = if (opacityPct == 100L)  "" else " op=${opacityPct}%"
        val tagSpeed   = if (speed == 1.0) "" else " spd=${speed}x"
        val tagPitch   = if (pitchFollow) " pitch↕" else ""
        val tagRect    =
            if (dstX == 0.0f && dstY == 0.0f && dstW == 1.0f && dstH == 1.0f) ""
            else " rect=${"%.2f".format(dstX)},${"%.2f".format(dstY)}," +
                 "${"%.2f".format(dstW)},${"%.2f".format(dstH)}"
        val label = if (outUs < 0)
            "[$name whole @${startUs / 1000}ms$tagTrack$tagGain$tagOpacity$tagSpeed$tagPitch$tagRect]"
        else
            "[$name ${inUs / 1000}-${outUs / 1000}ms @${startUs / 1000}ms$tagTrack$tagGain$tagOpacity$tagSpeed$tagPitch$tagRect]"
        pendingClips.add(ClipSpec(source, trackId, inUs, outUs, startUs,
                                  gain, opacity, effect, label,
                                  dstX, dstY, dstW, dstH, speed, pitchFollow))
        refreshClipsText()
        // Refresh control state — the Reverse button enables on a non-empty
        // pending clip list (it sets up renditions before Prepare).
        updateControls()
        statusText.text = "added clip ${pendingClips.size}: $label"
    }

    private fun refreshClipsText() {
        clipsText.text = if (pendingClips.isEmpty())
            "clips: (none — Prepare uses the URL above whole)"
        else
            "clips (${pendingClips.size}):\n" +
                pendingClips.mapIndexed { i, c ->
                    val rev = if (c.reversed) " ↺rev" else ""
                    val kf = if (c.keyframes.isEmpty()) "" else
                        " ◆kf×${c.keyframes.size}"
                    " [$i] ${c.label} fx=${c.effect}$rev$kf"
                }.joinToString("\n")
    }

    // Append an Effect Track span (issues 0017 / 0018). The spinner-selected
    // effect re-processes either the whole composite (target empty = Scope
    // global) or one specific media track's picture pre-composite (target =
    // track id), over [start, end) ms.
    private fun onAddFxSpan() {
        if (editor != null) { toast("tap Stop first to edit fx spans"); return }
        val effect  = selectedEffect()
        val startMs = parseMs(clipFxStartInput, 0L).coerceAtLeast(0L)
        val endMs   = parseMs(clipFxEndInput, -1L)
        if (endMs <= startMs) { toast("fx end must be > start (ms)"); return }
        val target  = clipFxTargetInput.text.toString().trim()
        pendingSpans.add(EffectSpanSpec(effect, startMs, endMs, target))
        refreshFxText()
        val scopeTag = if (target.isEmpty()) "global" else "track:$target"
        statusText.text =
            "added fx span ${pendingSpans.size}: $effect ${startMs}-${endMs}ms ($scopeTag)"
    }

    private fun refreshFxText() {
        fxText.text = if (pendingSpans.isEmpty())
            "fx spans: (none)"
        else
            "fx spans (${pendingSpans.size}):\n" +
                pendingSpans.joinToString("\n") {
                    val scope = if (it.targetTrackId.isEmpty()) "global"
                                else "track:${it.targetTrackId}"
                    " • ${it.effect} ${it.startMs}-${it.endMs}ms ($scope)"
                }
    }

    // Append a boundary Transition (ADR-0029) between the clip at [after idx]
    // (outgoing) and the next clip on [txn track]. Both clips must already be on
    // the pending list, share the typed track id, and abut (gap=0). We sanity-
    // check that locally so a tester gets immediate feedback; the core re-runs
    // the full abut/fit validation at prepare and surfaces any failure there.
    private fun onAddTransition() {
        if (editor != null) { toast("tap Stop first to edit transitions"); return }
        // Resolve the track id the same way onAddClip does: blank txn track maps
        // to "track-0" (the implicit single track), matching the core's
        // norm_track_id so the index lines up with what was added.
        val typed   = txnTrackInput.text.toString().trim()
        val trackId = if (typed.isNotEmpty()) typed else "track-0"
        val after   = parseMs(txnAfterInput, 0L).toInt().coerceAtLeast(0)
        val durMs   = parseMs(txnDurInput, 1000L)
        if (durMs <= 0) { toast("transition dur must be > 0 ms"); return }

        // The outgoing clip is `after` and the incoming is `after+1` within this
        // track's clips ordered by timeline_start. Build that ordered view from
        // the pending list so the index check matches the core's ordering.
        val onTrack = pendingClips.filter { it.trackId == trackId }
            .sortedBy { it.timelineStartUs }
        if (onTrack.size < 2) {
            toast("track '$trackId' needs ≥2 clips before a transition"); return
        }
        if (after + 1 > onTrack.size - 1) {
            toast("after idx $after has no next clip on '$trackId' " +
                  "(max ${onTrack.size - 2})"); return
        }

        if (transitionNames.isEmpty()) { toast("no transition definitions"); return }
        val sel  = txnKindSpinner.selectedItemPosition.coerceIn(0, transitionNames.size - 1)
        val name = transitionNames[sel]

        pendingTransitions.add(TransitionSpec(trackId, after, durMs, name))
        refreshTxnText()
        statusText.text =
            "added transition ${pendingTransitions.size}: $trackId after #$after, $name ${durMs}ms"
    }

    private fun refreshTxnText() {
        txnText.text = if (pendingTransitions.isEmpty())
            "transitions: (none)"
        else
            "transitions (${pendingTransitions.size}):\n" +
                pendingTransitions.joinToString("\n") {
                    " • ${it.trackId} after #${it.afterIndex} · ${it.name} ${it.durMs}ms"
                }
    }

    private fun onPrepare() {
        if (editor != null) { toast("tap Stop first to re-prepare"); return }
        val source = resolveSource() ?: return

        val e = NativeEditor()
        e.setListener(editorListener)
        // Work dir for reversed renditions (倒放, ADR-0031). Harmless if no clip
        // is reversed; required so prepare() can map a reversed clip to its
        // cached rendition (produced earlier by materializeReversals()).
        e.setWorkDir(cacheDir.absolutePath)
        if (!e.setPreviewSurface(surfaceView.holder.surface)) {
            toast("setPreviewSurface failed"); e.release(); return
        }

        val summary: String
        if (pendingClips.isEmpty()) {
            // No explicit list: prepare the URL above as a single whole clip.
            val effect = selectedEffect()
            lastEffect = effect
            if (!e.addClip(source, listOf(EffectInstance(effect)))) {
                toast("addClip failed"); e.release(); return
            }
            summary = "1 clip · effect=$effect · $source"
        } else {
            for (c in pendingClips) {
                // Keyframe demo (ADR-0033/0034): stage the user-placed Keyframes
                // (channel, source-time µs, value) BEFORE adding the clip; the next
                // addClip consumes them into its animated Property Curves. ≥2 points
                // on one channel animate it; 1 is a constant.
                for ((ch, tUs, v) in c.keyframes) {
                    e.stageKeyframe(ch, tUs, v)
                }
                // Always go through the full descriptor overload — a default
                // trackId="" + gain=1.0 collapses to the legacy single-track
                // path inside the Mixer (issue 0014), and we want one code path
                // to exercise from the demo for both single- and multi-track
                // scenarios.
                val ok = e.addClip(
                    c.source,
                    c.sourceInUs, c.sourceOutUs, c.timelineStartUs,
                    c.trackId, c.gain, c.opacity,
                    listOf(EffectInstance(c.effect)),
                    dstX = c.dstX, dstY = c.dstY,
                    dstW = c.dstW, dstH = c.dstH,
                    speed = c.speed,
                    pitchFollow = c.pitchFollow,
                    freezeDurationUs = c.freezeDurationUs,
                    reversed = c.reversed,
                )
                if (!ok) { toast("addClip failed: ${c.label}"); e.release(); return }
            }
            lastEffect = pendingClips.first().effect
            val tracks = pendingClips.map { it.trackId }.distinct().size
            val totalEndMs = (trackEndUs.values.maxOrNull() ?: 0L) / 1000
            summary = "${pendingClips.size} clips · ${tracks} track(s) · timeline=${totalEndMs}ms"
        }

        // Global Effect Track spans (issue 0017): add before prepare so the
        // Compositor sees them when the timeline opens.
        for (s in pendingSpans) {
            // targetTrackId="" = global scope; non-empty = track:<id> scope
            // (issue 0018). The native side validates that the target id is a
            // declared media track, so a typo here turns the call into false.
            val ok = e.addEffectSpan(
                EffectInstance(s.effect),
                s.startMs * 1000L, s.endMs * 1000L,
                targetTrackId = s.targetTrackId,
            )
            if (!ok) {
                val scope = if (s.targetTrackId.isEmpty()) "global"
                            else "track:${s.targetTrackId}"
                toast("addEffectSpan failed: ${s.effect} ${s.startMs}-${s.endMs}ms ($scope)")
                e.release(); return
            }
        }

        // Boundary Transitions (ADR-0029): add before prepare so the Compositor
        // sees them when the timeline opens and prewarms their frozen frames.
        // Stashed in the Editor, they apply to BOTH preview and export.
        for (t in pendingTransitions) {
            if (!e.addTransition(t.trackId, t.afterIndex, t.durMs * 1000L, t.name)) {
                toast("addTransition failed: ${t.trackId} after #${t.afterIndex} " +
                      "${t.name} ${t.durMs}ms")
                e.release(); return
            }
        }

        // Text Clip overlay (花字/字幕, ADR-0036): register the bundled font and
        // add a Text Clip spanning the timeline on a dedicated top track. Added
        // after the media clips so its (undeclared) track id sorts on TOP. The
        // box fills the canvas; the MSDF Text Pass renders the glyphs with
        // transparency between them, so the video shows through.
        pendingTextOverlay?.let { txt ->
            if (registerDefaultFont(e)) {
                val totalEndUs = trackEndUs.values.maxOrNull() ?: 0L
                val durUs = if (totalEndUs > 0L) totalEndUs else 5_000_000L
                // Stage the entrance-animation Keyframes (timeline-relative for a
                // still Text Clip) BEFORE addTextClip; the next add consumes them
                // into the clip's Property Curves (ADR-0033/0036).
                for ((ch, tMs, v) in textAnimKeyframes(pendingTextAnim)) {
                    e.stageKeyframe(ch, tMs * 1000L, v)
                }
                // 逐字 per-glyph TextAnim (issue 0038) — staged into the clip's
                // text_anim, disjoint from the whole-block staging above. Empty
                // preset is a no-op and falls back to the static cache fast path.
                e.stageTextAnim(perGlyphPreset(pendingTextPerGlyph))
                if (!e.addTextClip(
                        content = txt,
                        timelineStartUs = 0L,
                        durationUs = durUs,
                        trackId = "zz-text-overlay",
                        size = 0.12f,
                        fillRgba = pendingTextFill,
                        style = pendingTextStyle,
                    )) {
                    toast("addTextClip failed")
                }
            }
        }

        if (!e.prepare()) {
            toast("prepare failed"); e.release(); return
        }
        editor   = e
        prepared = true
        playing  = false
        updateControls()
        val fxNote = if (pendingSpans.isEmpty()) "" else " · ${pendingSpans.size} fx span(s)"
        val txnNote = if (pendingTransitions.isEmpty()) "" else " · ${pendingTransitions.size} transition(s)"
        statusText.text = "prepared · $summary$fxNote$txnNote"
        // Scrub-cache proxy fill happens entirely in the C++ core now: each
        // VideoTrack runs a dedicated decode source that downscales proxies on
        // the GPU (ADR-0014). The C++ side gates the fill on play/pause via
        // ADR-0015, so the Kotlin demo has nothing to do here.
    }

    private fun onPlayPause() {
        val e = editor ?: return
        if (!prepared) return
        if (playing) {
            if (!e.pause()) { toast("pause failed"); return }
            playing = false
            stopProgressTicker()
            statusText.text = "paused @ ${e.positionUs() / 1000L}ms / ${durationMs}ms"
        } else {
            if (!e.play()) { toast("play failed"); return }
            playing = true
            startProgressTicker()
            statusText.text = "playing · effect=${lastEffect ?: "?"}"
        }
        updateControls()
    }

    // Kick off a modal export of the prepared timeline (ADR-0009). start_export
    // flattens the editor's clip list and tears the preview timeline down, so we
    // must already be prepared and we drop our preview state once it starts. The
    // file lands in the app's external files dir (no storage permission needed);
    // the done callback toasts the path. Progress drives statusText.
    private fun onExport() {
        val e = editor
        if (e == null || !prepared) { toast("Prepare first, then Export"); return }
        if (playing) { toast("Pause before exporting"); return }
        if (exporting) { toast("export already running"); return }

        val width  = parseMs(expWInput, 720L).toInt().coerceIn(16, 7680)
        val height = parseMs(expHInput, 1280L).toInt().coerceIn(16, 4320)
        val fps    = parseMs(expFpsInput, 30L).toInt().coerceIn(1, 240)
        val codec  = expCodecInput.text.toString().trim().ifEmpty { "h264" }

        // Preferred /sdcard/AVF/ (adb pull-friendly; needs All-files access, same
        // policy as the log sink). Fall back to the app-private external dir when
        // that access isn't granted so the export still produces a file.
        val out = resolveExportFile()
        if (out == null) { toast("no writable export dir"); return }

        if (!e.startExport(out.absolutePath, codec, width, height, fps)) {
            toast("startExport failed (clips empty / already running?)"); return
        }

        // Export owns the timeline now: the preview graph is being torn down in
        // the core, so reflect that — the preview is gone until the next Prepare.
        exporting = true
        prepared  = false
        playing   = false
        stopProgressTicker()
        updateControls()
        statusText.text = "exporting ${width}x${height}@${fps} $codec → ${out.absolutePath} · 0%"
    }

    // Pick the export output file. Preferred is /sdcard/AVF/ (mkdirs), which is
    // adb pull-friendly but needs MANAGE_EXTERNAL_STORAGE ("All files access",
    // same as the log sink). When that isn't granted (or the dir can't be
    // created), fall back to the app-private external dir, which needs no
    // permission. Returns null only if neither parent is usable.
    private fun resolveExportFile(): File? {
        val name = "avf_export_${System.currentTimeMillis()}.mp4"
        val canUsePreferred =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                Environment.isExternalStorageManager()
            else true
        if (canUsePreferred) {
            val dir = File("/sdcard/AVF")
            if (dir.exists() || dir.mkdirs()) return File(dir, name)
        }
        val fallback = getExternalFilesDir(null) ?: filesDir ?: return null
        return File(fallback, name)
    }

    // Frame-step while paused. step(-1)/step(+1) land on the exact adjacent
    // frame; the bar follows on the next position tick (we also refresh it
    // promptly here so the UI feels responsive).
    private fun stepFrame(dir: Int) {
        val e = editor ?: return
        if (!prepared || playing) return  // paused-only
        if (!e.step(dir)) { toast("step failed"); return }
        // The worker applies the step asynchronously; refresh the bar shortly
        // after so it reflects the new playhead.
        mainHandler.postDelayed({
            if (!userSeeking && durationMs > 0) {
                val posUs = e.positionUs()
                if (posUs >= 0) {
                    val posMs = posUs / 1000L
                    scrubBar.progress = msToBar(posMs)
                    statusText.text = "frame @ ${posMs}ms / ${durationMs}ms"
                }
            }
        }, 80L)
    }

    // Reverse (倒放, ADR-0031). Mark the selected pending clip(s) reversed, then
    // kick off an async materialization of the reversed renditions on a transient
    // editor. When onReverseDone(true) fires we release it and auto-Prepare, so
    // the preview plays each reversed clip's span backwards. `reverse_idx` picks a
    // single 0-based clip; empty reverses the WHOLE timeline (every clip). Reverse
    // is a per-Clip property in the engine (ADR-0031), so a single-clip selection
    // needs no special engine path — only that clip's source gets materialized.
    private fun onReverse() {
        if (editor != null) { toast("tap Stop first"); return }
        if (reversing) { toast("reversing… wait"); return }
        if (pendingClips.isEmpty()) { toast("add clips first"); return }

        val idxText = reverseIdxInput.text.toString().trim()
        val selected = if (idxText.isEmpty()) null else idxText.toIntOrNull()
        if (idxText.isNotEmpty() && (selected == null ||
                selected !in pendingClips.indices)) {
            toast("clip idx must be 0..${pendingClips.size - 1} (or empty for all)")
            return
        }

        // Flip reversed on the selected clip (or all when none selected). Freeze
        // clips ignore reversed; non-selected clips stay forward.
        for (i in pendingClips.indices) {
            pendingClips[i] = pendingClips[i].copy(
                reversed = (selected == null || selected == i))
        }
        refreshClipsText()

        val e = NativeEditor()
        e.setListener(editorListener)
        if (!e.setWorkDir(cacheDir.absolutePath)) {
            toast("setWorkDir failed"); e.release(); return
        }
        // Add the clips so materialize_reversals can see which sources to reverse.
        // No preview surface / prepare — this editor only produces renditions.
        for (c in pendingClips) {
            val ok = e.addClip(
                c.source, c.sourceInUs, c.sourceOutUs, c.timelineStartUs,
                c.trackId, c.gain, c.opacity, listOf(EffectInstance(c.effect)),
                dstX = c.dstX, dstY = c.dstY, dstW = c.dstW, dstH = c.dstH,
                speed = c.speed, pitchFollow = c.pitchFollow,
                freezeDurationUs = c.freezeDurationUs, reversed = c.reversed,
            )
            if (!ok) { toast("addClip failed: ${c.label}"); e.release(); return }
        }
        if (!e.materializeReversals()) {
            toast("materializeReversals failed"); e.release(); return
        }
        reverseEditor = e
        reversing = true
        updateControls()
        statusText.text = "reversing… 0%"
    }

    // Keyframe demo (关键帧, ADR-0033/0034). Place ONE Keyframe at a time on the
    // selected pending clip: the `kf_channel` spinner picks the property (Opacity
    // / Scale / TranslateX / TranslateY / Rotation), `kf_time` is its source-time
    // (ms within the clip) and `kf_val` the value there (opacity 0..1; scale a
    // multiplier e.g. 1.5; translate canvas-fraction e.g. 0.3; rotation degrees
    // e.g. 90). Tap repeatedly to build a multi-Keyframe curve per channel; ≥2
    // points on one channel animate it. `reverse_idx` selects the clip (empty =
    // all). Long-press to clear. Keyframes are source-time anchored, so they
    // stick to content under trim/Speed/Reverse.
    private fun onKeyframe() {
        if (editor != null) { toast("tap Stop first"); return }
        if (pendingClips.isEmpty()) { toast("add clips first"); return }

        val selected = selectedClipIndexOrNull() ?: return  // null = invalid input
        val tUs = parseMs(kfTimeInput, -1L) * 1000L
        if (tUs < 0) { toast("kf time (ms) required"); return }
        val v = kfValInput.text.toString().trim().toFloatOrNull()
        if (v == null) { toast("kf value required"); return }
        val ch = keyframeChannel()

        var n = 0
        for (i in pendingClips.indices) {
            if (selected == ALL_CLIPS || selected == i) {
                val keys = pendingClips[i].keyframes + Triple(ch, tUs, v)
                pendingClips[i] = pendingClips[i].copy(keyframes = keys)
                n = keys.count { it.first == ch }
            }
        }
        refreshClipsText()
        updateControls()
        toast("${kfChannelName(ch)} kf @${tUs / 1000}ms = $v (×$n)")
    }

    // Long-press the keyframe button: clear ALL of the selected clip's Keyframes.
    private fun onClearKeyframes() {
        if (editor != null) { toast("tap Stop first"); return }
        if (pendingClips.isEmpty()) return
        val selected = selectedClipIndexOrNull() ?: return
        for (i in pendingClips.indices) {
            if (selected == ALL_CLIPS || selected == i) {
                pendingClips[i] = pendingClips[i].copy(keyframes = emptyList())
            }
        }
        refreshClipsText()
        toast("keyframes cleared")
    }

    // The CHANNEL_* ordinal currently chosen in the kf_channel spinner.
    private fun keyframeChannel(): Int = when (kfChannelSpinner.selectedItemPosition) {
        1 -> NativeEditor.CHANNEL_SCALE
        2 -> NativeEditor.CHANNEL_TRANSLATE_X
        3 -> NativeEditor.CHANNEL_TRANSLATE_Y
        4 -> NativeEditor.CHANNEL_ROTATION
        else -> NativeEditor.CHANNEL_OPACITY
    }

    private fun kfChannelName(ch: Int): String = when (ch) {
        NativeEditor.CHANNEL_SCALE -> "scale"
        NativeEditor.CHANNEL_TRANSLATE_X -> "tx"
        NativeEditor.CHANNEL_TRANSLATE_Y -> "ty"
        NativeEditor.CHANNEL_ROTATION -> "rot"
        else -> "opacity"
    }

    // Resolve the `reverse_idx` field to a clip index, [ALL_CLIPS] for empty, or
    // null (with a toast) when the input is a bad/out-of-range number.
    private fun selectedClipIndexOrNull(): Int? {
        val idxText = reverseIdxInput.text.toString().trim()
        if (idxText.isEmpty()) return ALL_CLIPS
        val sel = idxText.toIntOrNull()
        if (sel == null || sel !in pendingClips.indices) {
            toast("clip idx must be 0..${pendingClips.size - 1} (or empty for all)")
            return null
        }
        return sel
    }

    // One-tap Freeze (定格, ADR-0032). At the paused playhead T, split the clip
    // under T on its track into up to three parts — before [in, srcAtT) | freeze
    // (holds srcAtT for N) | after [srcAtT, out) — and ripple the after part plus
    // every later clip right by N. Then rebuild the pending list, re-Prepare, and
    // land on the frozen frame. Mirrors 剪映's 定格: a separate still clip born
    // from the playhead. Demo-grade: operates on the single clip under T (clips
    // on OTHER tracks that straddle T are only shifted, not split).
    private fun onFreeze() {
        val e = editor ?: return
        if (!prepared || playing) { toast("Prepare & pause first"); return }
        val tUs = e.positionUs().coerceAtLeast(0L)
        val tMs = tUs / 1000L
        val nUs = parseMs(freezeDurInput, 2000L).coerceAtLeast(1L) * 1000L
        val durUs = durationMs * 1000L

        // Effective source-out of a clip (resolve a lone whole clip's "-1" from
        // the reported timeline duration; correct for the common speed-1 case).
        fun effOutUs(c: ClipSpec): Long =
            if (c.sourceOutUs >= 0) c.sourceOutUs
            else c.sourceInUs + (durUs * c.speed).toLong()
        fun clipEndUs(c: ClipSpec): Long =
            if (c.freezeDurationUs > 0) c.timelineStartUs + c.freezeDurationUs
            else c.timelineStartUs + ((effOutUs(c) - c.sourceInUs) / c.speed).toLong()

        // The clip list to operate on: the explicit pending list, or a synthesized
        // whole-source clip when the user just Prepared a URL with no clips.
        val base: List<ClipSpec> = if (pendingClips.isNotEmpty()) {
            pendingClips.toList()
        } else {
            val src = resolveSource() ?: return
            listOf(ClipSpec(src, "track-0", 0L, durUs, 0L, 1.0f, 1.0f,
                            selectedEffect(), "[whole]"))
        }

        // Find the (non-freeze) clip the playhead sits inside.
        val ti = base.indexOfFirst { c ->
            c.freezeDurationUs <= 0 && tUs >= c.timelineStartUs && tUs < clipEndUs(c)
        }
        if (ti < 0) { toast("playhead is not on a clip — seek onto one first"); return }
        val tgt   = base[ti]
        val outUs = effOutUs(tgt)
        val srcAtT = tgt.sourceInUs + ((tUs - tgt.timelineStartUs) * tgt.speed).toLong()
        if (srcAtT !in (tgt.sourceInUs)..(outUs)) {
            toast("playhead maps outside the clip trim"); return
        }

        // Split-aware transitions are out of scope for the demo: the index-based
        // pending transitions would point at the wrong clips after a split.
        if (pendingTransitions.isNotEmpty()) {
            pendingTransitions.clear()
            refreshTxnText()
            toast("cleared transitions (clip indices changed by the split)")
        }

        val name = tgt.source.substringAfterLast('/')
        val parts = mutableListOf<ClipSpec>()
        // before [in, srcAtT) — only if there is real footage before T.
        if (srcAtT - tgt.sourceInUs > 1000L) {
            parts += tgt.copy(
                sourceOutUs = srcAtT,
                label = "[$name ${tgt.sourceInUs / 1000}-${srcAtT / 1000}ms @${tgt.timelineStartUs / 1000}ms trk=${tgt.trackId}]",
                freezeDurationUs = 0L,
            )
        }
        // freeze (holds srcAtT for N), on the same track, starting at T.
        parts += tgt.copy(
            sourceInUs = srcAtT,
            sourceOutUs = -1L,
            timelineStartUs = tUs,
            freezeDurationUs = nUs,
            label = "[$name FREEZE @${srcAtT / 1000}ms for ${nUs / 1000}ms @${tUs / 1000}ms trk=${tgt.trackId}]",
        )
        // after [srcAtT, out) — only if there is real footage after T. Rippled by N.
        if (outUs - srcAtT > 1000L) {
            parts += tgt.copy(
                sourceInUs = srcAtT,
                sourceOutUs = outUs,
                timelineStartUs = tUs + nUs,
                label = "[$name ${srcAtT / 1000}-${outUs / 1000}ms @${(tUs + nUs) / 1000}ms trk=${tgt.trackId}]",
                freezeDurationUs = 0L,
            )
        }

        // Rebuild: keep clips before the target as-is, drop the target, insert the
        // parts, and ripple every OTHER clip starting at/after T right by N.
        val rebuilt = mutableListOf<ClipSpec>()
        for ((i, c) in base.withIndex()) {
            if (i == ti) { rebuilt += parts; continue }
            rebuilt += if (c.timelineStartUs >= tUs)
                c.copy(timelineStartUs = c.timelineStartUs + nUs)
            else c
        }

        // Recompute per-track running ends so a later "Add clip" ripples correctly.
        trackEndUs.clear()
        for (c in rebuilt) {
            val end = clipEndUs(c)
            trackEndUs[c.trackId] = maxOf(trackEndUs[c.trackId] ?: 0L, end)
        }

        // Commit the new list, then re-Prepare and land on the frozen frame.
        releaseEditor()
        pendingClips.clear()
        pendingClips.addAll(rebuilt)
        refreshClipsText()
        onPrepare()
        if (editor != null) {
            editor?.seek(tUs, interactive = false)
            statusText.text = "froze @ ${tMs}ms for ${nUs / 1000}ms · ${pendingClips.size} clips"
        }
    }

    // Text Clip overlay (花字/字幕, ADR-0036): stash the typed text and rebuild
    // the timeline so onPrepare() registers the bundled font and adds a Text Clip
    // on a dedicated top track (composited over the media tracks).
    private fun onAddText() {
        val txt = textInput.text.toString().trim()
        if (txt.isEmpty()) { toast("type some text first"); return }
        if (exporting || reversing) { toast("busy"); return }
        pendingTextOverlay = txt
        pendingTextAnim = textAnimSpinner.selectedItemPosition.coerceIn(0, TEXT_ANIMS.size - 1)
        pendingTextPerGlyph = textPerGlyphSpinner.selectedItemPosition
            .coerceIn(0, PER_GLYPH_ANIMS.size - 1)
        // Compose the style: the chosen preset's outline/shadow/background, plus
        // the alignment and line-spacing controls (ADR-0036/0037).
        val presetIdx = textStyleSpinner.selectedItemPosition.coerceIn(0, TEXT_STYLES.size - 1)
        val align = textAlignSpinner.selectedItemPosition.coerceIn(0, 2)
        val lineSpacing = 1.0f + lineSpacingBar.progress / 20.0f  // 1.0..2.0
        val preset = TEXT_STYLES[presetIdx]
        pendingTextFill = preset.fillRgba
        val base = preset.style
        pendingTextStyle =
            if (base == null && align == 0 && lineSpacing == 1.0f) {
                null  // plain fill, default layout
            } else {
                (base ?: TextStyle()).copy(align = align, lineSpacing = lineSpacing)
            }
        if (editor != null) releaseEditor()   // re-prepare with the overlay
        onPrepare()
    }

    // Text Clip style presets (描边/阴影/背景, ADR-0036/0037). Each is a display name
    // + a fill colour (0xRRGGBBAA) + a TextStyle (or null for plain fill).
    // Alignment and line spacing come from their own controls and are merged on
    // top in onAddText(); the fill colour is passed to addTextClip's fillRgba.
    private data class StylePreset(
        val name: String,
        val fillRgba: Long = 0xFFFFFFFFL,
        val style: TextStyle? = null,
    )

    private val TEXT_STYLES: List<StylePreset> = listOf(
        StylePreset("无 None"),
        StylePreset(
            "白字黑边 Outline",
            style = TextStyle(outlineWidth = 0.10f, outlineRgba = 0x000000FFL),
        ),
        StylePreset(
            "描边+阴影 Outline+Shadow",
            style = TextStyle(
                outlineWidth = 0.08f,
                outlineRgba = 0x000000FFL,
                shadowEnabled = true,
                shadowDx = 0.05f,
                shadowDy = 0.05f,
                shadowSoftness = 0.03f,
                shadowRgba = 0x000000B0L,
            ),
        ),
        StylePreset(
            "卡片背景 Card",
            style = TextStyle(
                backgroundEnabled = true,
                backgroundRgba = 0xE53935E0L,
                backgroundRadius = 0.25f,
                backgroundPadding = 0.20f,
            ),
        ),
        StylePreset(
            "黄字黑边阴影 Caption",
            fillRgba = 0xFFEB3BFFL,  // 剪映-style yellow
            style = TextStyle(
                outlineWidth = 0.09f,
                outlineRgba = 0x000000FFL,
                shadowEnabled = true,
                shadowDx = 0.04f,
                shadowDy = 0.06f,
                shadowSoftness = 0.04f,
                shadowRgba = 0x000000A0L,
            ),
        ),
        StylePreset(
            "彩虹渐变 Rainbow",  // whole-block vertical Gradient Fill + thin outline
            style = TextStyle(
                gradientAngle = 90.0f,  // top→bottom
                gradientStopPositions = floatArrayOf(0.0f, 0.5f, 1.0f),
                gradientStopColors = longArrayOf(
                    0xFF3B30FFL,  // red
                    0xFFCC00FFL,  // yellow
                    0x00C2FFFFL,  // cyan
                ),
                outlineWidth = 0.05f,
                outlineRgba = 0x000000FFL,
            ),
        ),
        StylePreset(
            "霓虹发光 Neon",  // soft cyan 外发光 bloom under white text
            fillRgba = 0xFFFFFFFFL,
            style = TextStyle(
                glowEnabled = true,
                glowRgba = 0x00E5FFFFL,  // cyan
                glowRadius = 0.25f,
                glowIntensity = 1.2f,
            ),
        ),
    )

    // Text Clip entrance-animation presets (文字关键帧动画, ADR-0033/0036). Each is a
    // display name + a list of (channel, timeline-relative ms, value) Keyframes
    // staged onto the Text Clip. ≥2 points on a channel animate it; since a Text
    // Clip is a still, the engine evaluates these curves in clip-relative
    // timeline-time, so the entrance plays as the playhead enters the span.
    private val TEXT_ANIMS: List<Pair<String, List<Triple<Int, Long, Float>>>> = listOf(
        "无 None" to emptyList(),
        "淡入 Fade" to listOf(
            Triple(NativeEditor.CHANNEL_OPACITY, 0L, 0f),
            Triple(NativeEditor.CHANNEL_OPACITY, 400L, 1f),
        ),
        "放大弹入 Pop" to listOf(
            Triple(NativeEditor.CHANNEL_OPACITY, 0L, 0f),
            Triple(NativeEditor.CHANNEL_OPACITY, 200L, 1f),
            Triple(NativeEditor.CHANNEL_SCALE, 0L, 0.4f),
            Triple(NativeEditor.CHANNEL_SCALE, 280L, 1.12f),
            Triple(NativeEditor.CHANNEL_SCALE, 440L, 1.0f),
        ),
        "飞入 Fly" to listOf(
            Triple(NativeEditor.CHANNEL_OPACITY, 0L, 0f),
            Triple(NativeEditor.CHANNEL_OPACITY, 260L, 1f),
            Triple(NativeEditor.CHANNEL_TRANSLATE_X, 0L, -0.4f),
            Triple(NativeEditor.CHANNEL_TRANSLATE_X, 420L, 0f),
        ),
        "旋转入场 Spin" to listOf(
            Triple(NativeEditor.CHANNEL_OPACITY, 0L, 0f),
            Triple(NativeEditor.CHANNEL_OPACITY, 260L, 1f),
            Triple(NativeEditor.CHANNEL_SCALE, 0L, 0.3f),
            Triple(NativeEditor.CHANNEL_SCALE, 500L, 1.0f),
            Triple(NativeEditor.CHANNEL_ROTATION, 0L, -180f),
            Triple(NativeEditor.CHANNEL_ROTATION, 500L, 0f),
        ),
    )

    private fun textAnimKeyframes(preset: Int): List<Triple<Int, Long, Float>> =
        TEXT_ANIMS.getOrElse(preset) { TEXT_ANIMS[0] }.second

    // Text Clip 逐字 per-glyph presets (issue 0038). Each is a display name + a
    // TextAnim (whose curves the Text Pass evaluates in clip-relative time,
    // phase-shifted by stagger_step per glyph in reading order). Empty TextAnim
    // ("无 None") collapses to ADR-0036 §8 static cache fast path.
    private val PER_GLYPH_ANIMS: List<Pair<String, TextAnim>> = listOf(
        "无 None"            to TextAnim(),
        "打字机 Typewriter"   to TextAnim.Presets.typewriter(staggerMs = 80),
        "弹入 PopIn"         to TextAnim.Presets.popIn(staggerMs = 60, durMs = 280),
        "上落 DropDown"      to TextAnim.Presets.dropDown(staggerMs = 70, durMs = 320),
    )

    private fun perGlyphPreset(idx: Int): TextAnim =
        PER_GLYPH_ANIMS.getOrElse(idx) { PER_GLYPH_ANIMS[0] }.second

    // Load the bundled default font (assets/fonts/NotoSansSC-Medium.ttf) into the
    // editor for Text Pass rasterization (ADR-0036). Noto Sans SC Medium covers
    // Latin+CJK in one face, so the single-font shaper (no v1 fallback cascade)
    // renders 中文 without tofu. Returns false on I/O error.
    private fun registerDefaultFont(e: NativeEditor): Boolean {
        return try {
            val bytes = assets.open("fonts/NotoSansSC-Medium.ttf").use { it.readBytes() }
            e.setDefaultFont(bytes)
        } catch (ex: Exception) {
            toast("font load failed: ${ex.message}")
            false
        }
    }

    private fun releaseEditor() {
        stopProgressTicker()
        mainHandler.removeCallbacks(repaintPreview)
        editor?.release()
        editor = null
        // Cancel + release any in-flight reverse materialization (its native
        // destructor signals cancel and joins the worker).
        reverseEditor?.release()
        reverseEditor = null
        reversing = false
        prepared = false
        playing = false
        durationMs = 0L
        userSeeking = false
        updateControls()
    }

    // --- Surface ----------------------------------------------------------

    // The editor captures and locks its preview surface at prepare() (see
    // onPrepare, which reads surfaceView.holder.surface directly) and rejects
    // any later set_preview_surface. So these callbacks only track readiness;
    // pushing the surface again here would just spam an ERROR log on every
    // relayout (e.g. when Play/Pause toggles the button label). To re-target a
    // surface, Stop + Prepare again (see the class doc).
    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        // The preview SurfaceView is a fixed 225x400dp box, so its size is
        // normally stable. But it still changes on rotation or surface recreate,
        // and a paused preview presented its frame only once — onto the old-size
        // surface — so the new surface shows black until playback redraws.
        // Re-present the current frame on a real size change, debounced so a
        // settle burst collapses to one redraw and a no-op pass (same size) does
        // nothing. Playing already redraws continuously, so skip then.
        val sizeChanged = (w != lastSurfaceW || h != lastSurfaceH)
        lastSurfaceW = w
        lastSurfaceH = h
        if (!sizeChanged || !prepared || playing) return
        mainHandler.removeCallbacks(repaintPreview)
        mainHandler.postDelayed(repaintPreview, repaintDebounceMs)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        // Force the next surfaceChanged to re-present (a recreated surface needs
        // the paused frame redrawn even if it comes back at the same size).
        lastSurfaceW = -1
        lastSurfaceH = -1
    }

    override fun onResume() {
        super.onResume()
        LogSinkInstaller.install(this, silentIfDenied = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseEditor()
        // picker auto-closes its PFD via lifecycle observer.
    }

    private val editorListener = object : NativeEditor.Listener {
        override fun onError(code: Int, message: String) {
            mainHandler.post {
                statusText.text = "error $code: $message"
                toast("error $code: $message")
            }
        }
        override fun onEos() {
            mainHandler.post {
                playing = false
                stopProgressTicker()
                if (durationMs > 0) scrubBar.progress = scrubBar.max
                updateControls()
                statusText.text = "EOS"
            }
        }
        override fun onFirstFrameRendered() {
            mainHandler.post {
                val durUs = editor?.durationUs() ?: -1L
                durationMs = if (durUs >= 0) durUs / 1000L else 0L
                updateControls()
                // Keep the bar synced even while paused (step/seek move it).
                startProgressTicker()
                statusText.text =
                    "prepared · first frame · effect=${lastEffect ?: "?"} · dur=${durationMs}ms"
            }
        }
        override fun onExportProgress(progress: Double) {
            mainHandler.post {
                if (!exporting) return@post
                val pct = (progress * 100).toInt().coerceIn(0, 100)
                statusText.text = "exporting · $pct%"
            }
        }
        override fun onExportDone(success: Boolean, message: String) {
            mainHandler.post {
                exporting = false
                // The preview timeline was torn down for the export; require a
                // fresh Prepare to preview again. The editor object is still
                // alive and its clip list intact, so another Export is possible.
                prepared = false
                playing  = false
                durationMs = 0L
                updateControls()
                statusText.text = if (success) "export done · $message" else "export FAILED · $message"
                toast(if (success) "export done: $message" else "export failed: $message")
            }
        }
        override fun onReverseProgress(progress: Double) {
            mainHandler.post {
                if (!reversing) return@post
                val pct = (progress * 100).toInt().coerceIn(0, 100)
                statusText.text = "reversing… $pct%"
            }
        }
        override fun onReverseDone(success: Boolean, message: String) {
            mainHandler.post {
                reversing = false
                // Release the transient materialize editor (its only job is done).
                reverseEditor?.release()
                reverseEditor = null
                if (success) {
                    // Renditions are cached; auto-Prepare so the preview plays the
                    // reversed clips. onPrepare builds a fresh editor that maps the
                    // reversed clips to the cached renditions.
                    statusText.text = "reversed · $message · preparing…"
                    updateControls()
                    onPrepare()
                } else {
                    updateControls()
                    statusText.text = "reverse FAILED · $message"
                    toast("reverse failed: $message")
                }
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
