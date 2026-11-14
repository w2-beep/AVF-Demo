package com.example.audio_video_framework_demo

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.ToggleButton
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.audio_video_framework_demo.shared.LogSinkInstaller

/**
 * Full-screen camera-style capture screen (ADR-0048).
 *
 * The preview fills the whole screen (center-crop, done natively) and the
 * controls float on top: a centre shutter flanked by prev/next effect arrows,
 * a flip-camera button, a landmark debug toggle, and a strength slider for the
 * Face Effects. Recording is not wired yet (a later slice); the shutter is a
 * placeholder that only toggles its own state.
 */
class CameraPreviewActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: SurfaceView
    private lateinit var statusText: TextView
    private lateinit var effectName: TextView
    private lateinit var intensityRow: LinearLayout
    private lateinit var intensityLabel: TextView
    private lateinit var recordButton: ImageButton

    private var cameraId = NativeCapture.CAMERA_FRONT
    private var surfaceReady = false

    private data class EffectChoice(val label: String, val nativeName: String)

    // One list for ordinary and Landmark Set-driven Face Effects. "" is the
    // pass-through chain. The prev/next arrows cycle through this list.
    private val effects = listOf(
        EffectChoice("无特效", ""),
        EffectChoice("灰度", "grayscale"),
        EffectChoice("复古", "retro"),
        EffectChoice("马赛克", "mosaic"),
        EffectChoice("暗角", "vignette"),
        EffectChoice("色差", "chromatic"),
        EffectChoice("瘦脸", "face-slim"),
        EffectChoice("大眼", "face-eye-enlarge"),
    )
    private var selectedEffect = 0
    private var showLandmarks = false
    // Face Effect warp strength as a fraction (1.0 = default); the SeekBar is
    // 0..200 %. Only shown/applied for face-* effects.
    private var effectIntensity = 1.0f
    // Placeholder recording state - real capture recording lands in a later
    // slice; for now the shutter just flips its look and toasts.
    private var recording = false

    private fun isFaceEffect(nativeName: String) = nativeName.startsWith("face-")

    // Fallback capture geometry only: the native side queries the camera for the
    // largest supported size that fits the screen and uses that instead. These
    // values apply only if that query fails.
    private val captureWidth = 1920
    private val captureHeight = 1080

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera_preview)
        supportActionBar?.hide()  // full-screen preview: drop the app title bar
        enterImmersive()

        // Route capture-path logs to the same file as the rest of the app so
        // /sdcard/AVF/avf-demo.log captures the preview session too.
        LogSinkInstaller.install(this, silentIfDenied = true)

        surfaceView = findViewById(R.id.preview_surface)
        statusText = findViewById(R.id.capture_status)
        effectName = findViewById(R.id.effect_name)
        intensityRow = findViewById(R.id.intensity_row)
        intensityLabel = findViewById(R.id.intensity_label)
        recordButton = findViewById(R.id.btn_record)

        surfaceView.holder.addCallback(this)

        findViewById<ImageButton>(R.id.btn_flip_camera).setOnClickListener { flipCamera() }
        findViewById<ImageButton>(R.id.btn_prev_effect).setOnClickListener {
            selectEffect(selectedEffect - 1)
        }
        findViewById<ImageButton>(R.id.btn_next_effect).setOnClickListener {
            selectEffect(selectedEffect + 1)
        }
        recordButton.setOnClickListener { toggleRecord() }

        findViewById<SeekBar>(R.id.intensity_seek).setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                    effectIntensity = progress / 100f
                    intensityLabel.text = "强度 $progress%"
                    if (NativeCapture.isRunning()) {
                        NativeCapture.setEffectIntensity(effectIntensity)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar) = Unit
                override fun onStopTrackingTouch(sb: SeekBar) = Unit
            })

        findViewById<ToggleButton>(R.id.btn_landmarks).setOnCheckedChangeListener { _, isChecked ->
            showLandmarks = isChecked
            if (NativeCapture.isRunning()) {
                NativeCapture.setLandmarkOverlay(isChecked)
            }
        }

        // Reflect the initial effect (index 0 = 无特效) in the label + slider.
        effectName.text = effects[selectedEffect].label
        updateIntensityVisibility()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()  // re-hide bars after a transient swipe-in
    }

    override fun onDestroy() {
        super.onDestroy()
        NativeCapture.stop()
    }

    // --- Surface ---

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        startPreview()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        NativeCapture.stop()
        statusText.text = "stopped"
    }

    // --- helpers ---

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun selectEffect(index: Int) {
        selectedEffect = ((index % effects.size) + effects.size) % effects.size
        effectName.text = effects[selectedEffect].label
        if (NativeCapture.isRunning()) {
            NativeCapture.setEffect(effects[selectedEffect].nativeName)
        }
        updateIntensityVisibility()
    }

    private fun toggleRecord() {
        recording = !recording
        recordButton.setImageResource(
            if (recording) R.drawable.shutter_recording else R.drawable.shutter_idle)
        toast(if (recording) "录制功能开发中" else "已停止")
    }

    private fun startPreview() {
        if (!surfaceReady) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            statusText.text = "camera permission denied"
            toast("grant camera permission and reopen")
            return
        }
        val ok = NativeCapture.start(
            surfaceView.holder.surface, assets, captureWidth, captureHeight, cameraId)
        if (ok) {
            NativeCapture.setEffect(effects[selectedEffect].nativeName)
            NativeCapture.setLandmarkOverlay(showLandmarks)
            NativeCapture.setEffectIntensity(effectIntensity)
            statusText.text =
                "preview: ${if (cameraId == NativeCapture.CAMERA_FRONT) "front" else "back"} " +
                NativeCapture.captureInfo()
        } else {
            statusText.text = "camera start failed (id=$cameraId)"
        }
    }

    private fun updateIntensityVisibility() {
        intensityRow.visibility =
            if (isFaceEffect(effects[selectedEffect].nativeName)) View.VISIBLE else View.GONE
    }

    private fun flipCamera() {
        cameraId = if (cameraId == NativeCapture.CAMERA_FRONT)
            NativeCapture.CAMERA_BACK else NativeCapture.CAMERA_FRONT
        NativeCapture.stop()
        startPreview()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}