package com.example.audio_video_framework_demo.studio

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.core.view.WindowCompat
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

    // Set just before launching the picker so onPicked knows whether the chosen
    // file is an image (→ Image Clip) or a video. The two import flows differ
    // only in how the file is probed and which clip kind the ViewModel builds.
    private var importingImage = false

    // Set just before launching the 画中画 picker (ADR-0006): the pick is routed to
    // EditorIntent.ImportOverlay (an Overlay lane) instead of Import (main track).
    // The 画中画 browse allows BOTH video and image, so [importingImage] is derived
    // from the picked file's MIME type rather than the launch site.
    private var importingOverlay = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge so the soft keyboard is reported as a WindowInsets.ime inset
        // (not a window resize/pan). Combined with windowSoftInputMode=adjustNothing,
        // the Compose root stays full-screen when the keyboard opens — the preview
        // canvas keeps its exact size and position, and only the bottom tool panel
        // (which opts in via imePadding) floats up above the keyboard. 剪映-style
        // floating: the keyboard overlays the bottom, it never pushes the canvas.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        LogSinkInstaller.install(this, silentIfDenied = true)

        picker = MediaSourcePicker(this)
        picker.callback = object : MediaSourcePicker.Callback {
            override fun onPicked(displayName: String, fd: Int) {
                val asOverlay = importingOverlay
                // For 画中画 the browse allows both kinds, so derive image-ness from
                // the picked file's MIME; the main-track flows set [importingImage].
                val asImage = if (asOverlay)
                    picker.pickedMimeType?.startsWith("image/") == true
                else
                    importingImage
                lifecycleScope.launch {
                    // An Image Clip decodes LAZILY in the native Image Pass, after
                    // the picker's fd is gone — so it needs a REAL absolute path,
                    // not a transient "/proc/self/fd/N". Copy the pick to the app
                    // cache and use that path. Video opens its fd eagerly, so the
                    // fd-backed sourcePath is fine.
                    val path = withContext(Dispatchers.IO) {
                        if (asImage) picker.materializeToCache("images") else picker.sourcePath
                    } ?: return@launch
                    val probed = withContext(Dispatchers.IO) {
                        if (asImage) probeImage(path) else probe(path)
                    }
                    val source = ImportSource(
                        path = path,
                        durationUs = if (probed.durationUs > 0) probed.durationUs else EditClip.DEFAULT_CLIP_US,
                        displayName = displayName,
                        width = probed.width,
                        height = probed.height,
                        isImage = asImage,
                    )
                    vm.dispatch(
                        if (asOverlay) EditorIntent.ImportOverlay(listOf(source))
                        else EditorIntent.Import(listOf(source)),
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
                    filmPresented = vm.filmPresented,
                    onSurfaceAvailable = vm::onSurfaceAvailable,
                    onSurfaceDestroyed = vm::onSurfaceDestroyed,
                    onImportClick = {
                        importingOverlay = false
                        importingImage = false
                        picker.requestRuntimePermissionsIfNeeded()
                        picker.launchBrowse()
                    },
                    onImportImageClick = {
                        importingOverlay = false
                        importingImage = true
                        picker.launchBrowse(arrayOf("image/*"))
                    },
                    onAddPipClick = {
                        // 画中画: pick a video OR image; onPicked derives the kind from
                        // the MIME and routes to EditorIntent.ImportOverlay.
                        importingOverlay = true
                        picker.requestRuntimePermissionsIfNeeded()
                        picker.launchBrowse(arrayOf("video/*", "image/*"))
                    },
                    onBack = { finish() },
                )
            }
        }
    }

    private data class Probed(val durationUs: Long, val width: Int, val height: Int)

    /** Bounds-only decode of an image's pixel dimensions (no full bitmap). The
     *  duration is left unset — an Image Clip's hold duration is a ViewModel
     *  default, not a property of the file. */
    private fun probeImage(path: String): Probed {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            Probed(-1L, opts.outWidth.coerceAtLeast(0), opts.outHeight.coerceAtLeast(0))
        } catch (_: Exception) {
            Probed(-1L, 0, 0)
        }
    }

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
