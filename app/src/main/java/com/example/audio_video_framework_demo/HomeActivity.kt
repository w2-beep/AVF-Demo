package com.example.audio_video_framework_demo

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.example.audio_video_framework_demo.shared.AppPermissions
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log

/**
 * Launcher screen. Two buttons routing to the two demos:
 *
 *   * "Player Demo" -> [PlayerActivity] (avf::Player + AndroidVideoSink)
 *   * "Editor Demo" -> [EditorActivity] (avf::Editor + AndroidGLVideoSink)
 *
 * Each demo owns its own SurfaceView and pipeline lifetime; they never
 * share state. This activity stays trivial on purpose — it only routes.
 *
 * It is also the ONE place we ask for the app's permissions at launch, so the
 * user grants everything once instead of dialogs popping up later when a demo
 * first touches the picker / camera / storage:
 *   1. runtime permissions (media read + camera + mic, see [AppPermissions]) via
 *      the system dialog;
 *   2. then "All files access" (MANAGE_EXTERNAL_STORAGE) via its Settings page —
 *      a special access that can't share the runtime dialog, so we chain it
 *      AFTER the dialog is answered to avoid the two prompts colliding.
 */
class HomeActivity : AppCompatActivity() {

    // Results are intentionally ignored: a denied permission just degrades the
    // relevant feature (and the picker re-asks on use). Registered as a field so
    // it exists before STARTED, as registerForActivityResult requires. When the
    // runtime dialog closes we chain into the All-files-access request.
    private val requestPerms =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            maybeRequestAllFilesAccess()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        val missing = AppPermissions.missing(this)
        // Chain: runtime dialog first, then All-files via its callback. If there's
        // nothing to ask at runtime, go straight to the All-files request.
        if (missing.isNotEmpty()) requestPerms.launch(missing)
        else maybeRequestAllFilesAccess()

        findViewById<Button>(R.id.btn_home_player).setOnClickListener {
            startActivity(Intent(this, PlayerActivity::class.java))
        }
        findViewById<Button>(R.id.btn_home_editor).setOnClickListener {
            startActivity(Intent(this, EditorActivity::class.java))
        }
        findViewById<Button>(R.id.btn_home_studio).setOnClickListener {
            startActivity(Intent(this, com.example.audio_video_framework_demo.studio.StudioActivity::class.java))
        }
        findViewById<Button>(R.id.btn_home_capture).setOnClickListener {
            startActivity(Intent(this, CameraPreviewActivity::class.java))
        }
        
        // runFaceDetectSmokeTest()
    }

    /** Open the "All files access" Settings page if not already granted. Opening
     *  Settings navigates away, so we only do it when actually needed. */
    private fun maybeRequestAllFilesAccess() {
        if (!AppPermissions.hasAllFilesAccess()) {
            AppPermissions.openAllFilesAccessSettings(this)
        }
    }
}
