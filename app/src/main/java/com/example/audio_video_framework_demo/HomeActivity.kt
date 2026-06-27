package com.example.audio_video_framework_demo

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity

/**
 * Launcher screen. Two buttons routing to the two demos:
 *
 *   * "Player Demo" -> [PlayerActivity] (avf::Player + AndroidVideoSink)
 *   * "Editor Demo" -> [EditorActivity] (avf::Editor + AndroidGLVideoSink)
 *
 * Each demo owns its own SurfaceView and pipeline lifetime; they never
 * share state. This activity stays trivial on purpose — it only routes.
 */
class HomeActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        findViewById<Button>(R.id.btn_home_player).setOnClickListener {
            startActivity(Intent(this, PlayerActivity::class.java))
        }
        findViewById<Button>(R.id.btn_home_editor).setOnClickListener {
            startActivity(Intent(this, EditorActivity::class.java))
        }
        findViewById<Button>(R.id.btn_home_studio).setOnClickListener {
            startActivity(Intent(this, com.example.audio_video_framework_demo.studio.StudioActivity::class.java))
        }
    }
}
