package com.example.audio_video_framework_demo.studio

import android.media.MediaMetadataRetriever
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.example.audio_video_framework_demo.shared.LogSinkInstaller
import com.example.audio_video_framework_demo.shared.MediaSourcePicker
import com.example.audio_video_framework_demo.studio.model.EditClip
import com.example.audio_video_framework_demo.studio.ui.StudioScreen
import com.example.audio_video_framework_demo.studio.ui.StudioTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Compose host for the 剪映-style Studio editor. Owns the [MediaSourcePicker]
 * and probes each picked file's duration (thumbnails are deferred to the
 * backend, ADR-0001) before handing an [ImportSource] to [StudioViewModel].
 */
class StudioActivity : ComponentActivity() {

    private val vm: StudioViewModel by viewModels()
    private lateinit var picker: MediaSourcePicker

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogSinkInstaller.install(this, silentIfDenied = true)

        picker = MediaSourcePicker(this)
        picker.callback = object : MediaSourcePicker.Callback {
            override fun onPicked(displayName: String, fd: Int) {
                val path = picker.sourcePath ?: return
                lifecycleScope.launch {
                    val durUs = withContext(Dispatchers.IO) { probeDurationUs(path) }
                    vm.dispatch(
                        EditorIntent.Import(
                            listOf(
                                ImportSource(
                                    path = path,
                                    durationUs = if (durUs > 0) durUs else EditClip.DEFAULT_CLIP_US,
                                    displayName = displayName,
                                ),
                            ),
                        ),
                    )
                }
            }
        }

        setContent {
            StudioTheme {
                val state by vm.state.collectAsStateWithLifecycle()
                StudioScreen(
                    state = state,
                    onIntent = vm::dispatch,
                    onSurfaceAvailable = vm::onSurfaceAvailable,
                    onSurfaceDestroyed = vm::onSurfaceDestroyed,
                    onImportClick = {
                        picker.requestRuntimePermissionsIfNeeded()
                        picker.launchBrowse()
                    },
                    onBack = { finish() },
                )
            }
        }
    }

    private fun probeDurationUs(path: String): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
            if (ms > 0) ms * 1000L else -1L
        } catch (_: Exception) {
            -1L
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }
}
