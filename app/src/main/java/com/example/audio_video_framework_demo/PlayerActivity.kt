package com.example.audio_video_framework_demo

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.audio_video_framework_demo.shared.LogSinkInstaller
import com.example.audio_video_framework_demo.shared.MediaSourcePicker

/**
 * Player-only demo screen.
 *
 * Pipes the SurfaceView straight to avf::Player on the native side and
 * exposes a tiny control surface (Open / Play / Pause / Stop / seek).
 * The native side dispatches lifecycle events back through
 * [NativePlayer.Listener] on avf's notify thread; we marshal everything
 * UI-visible onto the main thread via [mainHandler].
 *
 * Editor preview lives in its own activity ([EditorActivity]). They no
 * longer share a SurfaceView — keeps state machines small and avoids
 * race windows where AndroidVideoSink and AndroidGLVideoSink both try
 * to hold the same surface.
 */
class PlayerActivity : AppCompatActivity(), SurfaceHolder.Callback,
    NativePlayer.Listener {

    private lateinit var surfaceView: SurfaceView
    private lateinit var uriInput:    EditText
    private lateinit var pickedText:  TextView
    private lateinit var statusText:  TextView
    private lateinit var seekBar:     SeekBar
    private lateinit var btnPrepare:  Button
    private lateinit var btnPlay:     Button
    private lateinit var btnPause:    Button
    private lateinit var btnStop:     Button
    private lateinit var btnSeekBack: Button
    private lateinit var btnSeekFwd:  Button
    private lateinit var btnBrowse:   Button
    private lateinit var swLoop:      Switch

    private lateinit var player: NativePlayer
    private lateinit var picker: MediaSourcePicker

    private val mainHandler = Handler(Looper.getMainLooper())

    // Surface readiness can race with prepare; cache the URI and re-trigger
    // once we have both. surfaceReady is also reset when the surface goes
    // away to avoid handing avf a dangling ANativeWindow.
    private var surfaceReady = false
    private var preparedOnce = false
    private var userSeeking  = false
    private var loopPlayback = true

    private val durationMs get() = player.durationMs().coerceAtLeast(0L)

    private val positionPoller = object : Runnable {
        override fun run() {
            if (!userSeeking) {
                val pos = player.positionMs()
                val dur = durationMs
                if (pos >= 0 && dur > 0) {
                    val ratio = (pos.toFloat() / dur.toFloat() * 1000f)
                        .toInt().coerceIn(0, 1000)
                    seekBar.progress = ratio
                    statusText.text  = "pos=${fmt(pos)} / dur=${fmt(dur)}"
                }
            }
            mainHandler.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        surfaceView = findViewById(R.id.video_surface)
        uriInput    = findViewById(R.id.uri_input)
        pickedText  = findViewById(R.id.picked_text)
        statusText  = findViewById(R.id.status_text)
        seekBar     = findViewById(R.id.seek_bar)
        btnPrepare  = findViewById(R.id.btn_prepare)
        btnPlay     = findViewById(R.id.btn_play)
        btnPause    = findViewById(R.id.btn_pause)
        btnStop     = findViewById(R.id.btn_stop)
        btnSeekBack = findViewById(R.id.btn_seek_back)
        btnSeekFwd  = findViewById(R.id.btn_seek_fwd)
        btnBrowse   = findViewById(R.id.btn_browse)
        swLoop      = findViewById(R.id.sw_loop)

        LogSinkInstaller.install(this)?.let { statusText.text = "log: $it" }

        player = NativePlayer(this)
        player.setListener(this)

        picker = MediaSourcePicker(this).apply {
            callback = object : MediaSourcePicker.Callback {
                override fun onPicked(displayName: String, fd: Int) {
                    // set_source_fd accepts only Idle. If a previous file
                    // is still prepared/playing, tear it down first.
                    if (player.prepareState() != NativePlayer.PrepareState.Idle) {
                        player.stop()
                        preparedOnce = false
                        seekBar.progress = 0
                    }
                    pickedText.text = "picked: $displayName  (fd=$fd)"
                    pickedText.visibility = View.VISIBLE
                    tryAutoPrepareForPickedFile()
                }
            }
        }

        surfaceView.holder.addCallback(this)

        btnPrepare.setOnClickListener { onPrepare() }
        btnPlay.setOnClickListener    { player.play()  }
        btnPause.setOnClickListener   { player.pause() }
        btnStop.setOnClickListener {
            player.stop()
            preparedOnce = false
            seekBar.progress = 0
            picker.closeCurrent()
            pickedText.visibility = View.GONE
            statusText.text = "stopped"
        }

        btnSeekBack.setOnClickListener { relativeSeek(-10_000L) }
        btnSeekFwd .setOnClickListener { relativeSeek(+10_000L) }

        btnBrowse.setOnClickListener { picker.launchBrowse() }

        swLoop.isChecked = loopPlayback
        swLoop.setOnCheckedChangeListener { _, checked ->
            loopPlayback = checked
            player.setLoop(checked)
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(sb: SeekBar?) { userSeeking = true }
            override fun onProgressChanged(sb: SeekBar?, p: Int, byUser: Boolean) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                userSeeking = false
                val dur = durationMs
                if (dur > 0 && preparedOnce) {
                    val target = (seekBar.progress / 1000.0 * dur).toLong()
                    player.seek(target)
                }
            }
        })

        picker.requestRuntimePermissionsIfNeeded()
        mainHandler.post(positionPoller)
    }

    override fun onResume() {
        super.onResume()
        // User may have just come back from the "All files access" settings
        // page; retry installing the preferred sink. install() is a no-op
        // if the path didn't change.
        LogSinkInstaller.install(this, silentIfDenied = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(positionPoller)
        player.release()
        // picker auto-closes its PFD via lifecycle observer.
    }

    // --- Surface ----------------------------------------------------------

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        player.setSurface(holder.surface)
        // Surface arriving after onPicked (typical when the SAF picker
        // tears down our SurfaceView) — kick the preview that was waiting
        // on surface readiness. No-op if no file is pending.
        tryAutoPrepareForPickedFile()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        // avf treats the Surface as immutable; re-binding on every change is
        // fine because nativeSetSurface handles the previous handle's
        // release via ANativeWindow_release inside avf.
        player.setSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        player.setSurface(null)
    }

    // --- Listener ---------------------------------------------------------

    override fun onPrepared(success: Boolean, message: String) {
        mainHandler.post {
            preparedOnce = success
            if (success) {
                // Stay in PAUSED. avf demuxer self-prerolls in PAUSED so the
                // first decoded frame ends up on SurfaceFlinger via vsink's
                // preroll path; on_first_frame_rendered() confirms it's
                // visible. Don't auto-play here — that's what the Play button
                // is for, and starting playback would defeat "preview".
                statusText.text = "previewing: dur=${fmt(durationMs)}"
            } else {
                statusText.text = "prepare failed: $message"
                toast("prepare failed: $message")
            }
        }
    }

    override fun onFirstFrameRendered() {
        mainHandler.post {
            if (preparedOnce) statusText.text = "preview ready · tap Play"
        }
    }

    override fun onError(code: Int, message: String) {
        mainHandler.post {
            statusText.text = "error $code: $message"
            toast("error $code: $message")
        }
    }

    override fun onStateChanged(from: Int, to: Int) {
        mainHandler.post { /* could surface state badge here */ }
    }

    override fun onEos() {
        // With loop mode enabled at prepare-time, EOS is suppressed by the
        // demuxer (it rearms an internal seek-to-0 instead). This callback
        // only fires when looping is off.
        mainHandler.post { statusText.text = "EOS" }
    }

    override fun onSeekDone(success: Boolean, positionMs: Long) {
        mainHandler.post { if (!success) toast("seek rejected") }
    }

    override fun onSeekComplete() {
        // First post-seek frame is on screen. Nothing to do — the polling
        // task picks the new position up automatically.
    }

    // --- helpers ---------------------------------------------------------

    private fun onPrepare() {
        if (!surfaceReady) { toast("waiting for surface…"); return }
        val fd = picker.currentFd
        val sourceLabel: String
        if (fd != null) {
            if (!player.setFd(fd)) { toast("setFd failed"); return }
            sourceLabel = "fd=$fd"
        } else {
            val uri = uriInput.text.toString().trim()
            if (uri.isEmpty()) { toast("uri is empty"); return }
            if (!player.setUri(uri)) { toast("setUri failed"); return }
            sourceLabel = uri
        }
        player.setLoop(loopPlayback)
        if (!player.prepareAsync()) { toast("prepareAsync failed"); return }
        statusText.text = "preparing $sourceLabel"
    }

    // Kick prepare for a freshly-picked file as soon as the surface is alive.
    // Idempotent: if either prerequisite is missing or a prepare is already
    // in flight, returns without side effects. Called from picker.onPicked()
    // and from surfaceCreated() so whichever event lands second triggers the
    // preview.
    private fun tryAutoPrepareForPickedFile() {
        val fd = picker.currentFd ?: return
        if (!surfaceReady) return
        val st = player.prepareState()
        if (st != NativePlayer.PrepareState.Idle &&
            st != NativePlayer.PrepareState.Failed) {
            return
        }
        if (!player.setFd(fd)) { toast("setFd failed"); return }
        player.setLoop(loopPlayback)
        if (!player.prepareAsync()) { toast("prepareAsync failed"); return }
        statusText.text = "preparing fd=$fd"
    }

    private fun relativeSeek(deltaMs: Long) {
        if (!preparedOnce) return
        val cur = player.positionMs().coerceAtLeast(0)
        val dur = durationMs
        val tgt = (cur + deltaMs).coerceIn(0L, if (dur > 0) dur else Long.MAX_VALUE)
        player.seek(tgt)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun fmt(ms: Long): String {
        if (ms < 0) return "--:--"
        val s = ms / 1000
        return String.format("%02d:%02d.%03d", s / 60, s % 60, ms % 1000)
    }
}
