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
                    val probed = withContext(Dispatchers.IO) { probe(path) }
                    vm.dispatch(
                        EditorIntent.Import(
                            listOf(
                                ImportSource(
                                    path = path,
                                    durationUs = if (probed.durationUs > 0) probed.durationUs else EditClip.DEFAULT_CLIP_US,
                                    displayName = displayName,
                                    width = probed.width,
                                    height = probed.height,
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

    private data class Probed(val durationUs: Long, val width: Int, val height: Int)

    private fun probe(path: String): Probed {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            // 90/270 rotation swaps the displayed aspect.
            val (dw, dh) = if (rot == 90 || rot == 270) h to w else w to h
            Probed(if (ms > 0) ms * 1000L else -1L, dw, dh)
        } catch (_: Exception) {
            Probed(-1L, 0, 0)
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }
}
