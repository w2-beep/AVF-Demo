package com.example.audio_video_framework_demo.shared

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.io.IOException

/**
 * Reusable media source picker for the demo activities.
 *
 * Wraps three pieces that every activity that wants to play / preview a
 * local video needs to deal with:
 *
 *   1. SAF document picker (content:// URI → ParcelFileDescriptor)
 *   2. Runtime permission request for the legacy /sdcard path
 *      (READ_MEDIA_VIDEO on 33+, READ_EXTERNAL_STORAGE otherwise)
 *   3. PFD lifecycle — kept alive until either a new file is picked
 *      ([launchBrowse] → [onPickedInternal]), the user clears it
 *      ([closeCurrent]), or the activity is destroyed (auto-closed via
 *      lifecycle observer).
 *
 * Usage:
 *
 *   val picker = MediaSourcePicker(this)            // in onCreate()
 *   picker.callback = object : MediaSourcePicker.Callback {
 *       override fun onPicked(displayName: String, fd: Int) { ... }
 *   }
 *   findViewById<Button>(R.id.btn_browse).setOnClickListener {
 *       picker.launchBrowse()
 *   }
 *
 * Then read [currentFd] / [procFdPath] / [pickedDisplayName] when needed.
 *
 * Construction MUST happen before STARTED state because
 * [ComponentActivity.registerForActivityResult] requires it.
 */
class MediaSourcePicker(
    private val host: ComponentActivity
) : DefaultLifecycleObserver {

    interface Callback {
        /** Called after [launchBrowse] returns a file. PFD is already cached. */
        fun onPicked(displayName: String, fd: Int)
    }

    var callback: Callback? = null

    private var pfd: ParcelFileDescriptor? = null
    private var displayName: String? = null
    private var realPath: String? = null
    private var pickedUri: Uri? = null

    /** Open file descriptor of the last picked file, or null if none. */
    val currentFd: Int? get() = pfd?.fd

    /**
     * "/proc/self/fd/N" path for the last picked fd, suitable for
     * passing as a URI to libraries that call open(2) (e.g. FFmpeg's
     * default file: protocol). Returns null if no file has been picked.
     */
    val procFdPath: String? get() = currentFd?.let { "/proc/self/fd/$it" }

    /**
     * Best-effort absolute filesystem path of the last picked file
     * (e.g. "/storage/emulated/0/Movies/test.mp4"), resolved from the SAF
     * URI via MediaStore's DATA column. Null if the file isn't backed by a
     * real path we can recover (e.g. a cloud / Downloads document provider),
     * in which case callers should fall back to [procFdPath].
     */
    val realFilePath: String? get() = realPath

    /**
     * Preferred source string for path-based consumers: the real
     * "/storage/..." path when we could recover it, otherwise the
     * "/proc/self/fd/N" fallback. Null if nothing is picked.
     */
    val sourcePath: String? get() = realPath ?: procFdPath

    val pickedDisplayName: String? get() = displayName

    /** MIME type of the last picked file (e.g. "image/jpeg", "video/mp4"), or null
     *  if unknown. Lets a caller that picks BOTH images and videos in one browse
     *  (画中画) tell which clip kind to build. */
    val pickedMimeType: String? get() = pickedUri?.let { host.contentResolver.getType(it) }

    /**
     * Copy the last picked file into the app cache dir and return its REAL
     * absolute path (e.g. "/data/.../cache/images/photo.jpg"), or null on
     * failure. Use for consumers that decode LAZILY / later — notably an Image
     * Clip's native Image Pass (stb_image fopen) — which must NOT be handed a
     * "/proc/self/fd/N" path: that fd is only valid while this picker's PFD is
     * open, so by the time the render thread decodes it the fd is gone and the
     * decode fails (black frame). Re-opens the URI with a fresh InputStream
     * (independent of the cached PFD's offset/lifetime). Does file IO — call off
     * the main thread. Never throws.
     */
    fun materializeToCache(subdir: String = "imported"): String? {
        val uri = pickedUri ?: return null
        val name = sanitizeFileName(displayName ?: "import_${System.currentTimeMillis()}")
        return try {
            val dir = java.io.File(host.cacheDir, subdir).apply { mkdirs() }
            val out = java.io.File(dir, name)
            host.contentResolver.openInputStream(uri)?.use { ins ->
                java.io.FileOutputStream(out).use { outs -> ins.copyTo(outs) }
            } ?: return null
            out.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        return cleaned.ifEmpty { "import_${System.currentTimeMillis()}" }
    }

    private val pickVideo: ActivityResultLauncher<Array<String>> =
        host.registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri: Uri? -> if (uri != null) onPickedInternal(uri) }

    // Permission outcome is intentionally ignored; failures surface later
    // when avf tries to open the file.
    private val requestPerm: ActivityResultLauncher<Array<String>> =
        host.registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { /* ignored */ }

    init {
        host.lifecycle.addObserver(this)
    }

    /** Launches the SAF picker filtered to the given MIME types (default: any
     *  video). Pass image MIME types to pick an image for an Image Clip. */
    fun launchBrowse(mimeTypes: Array<String> = arrayOf("video/*")) {
        pickVideo.launch(mimeTypes)
    }

    /**
     * Asks for storage read permission if not yet granted. Only needed
     * when the user types a /sdcard path directly; SAF needs no
     * permission.
     */
    fun requestRuntimePermissionsIfNeeded() {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.READ_MEDIA_VIDEO
        else
            Manifest.permission.READ_EXTERNAL_STORAGE
        val granted = ContextCompat.checkSelfPermission(host, perm) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) requestPerm.launch(arrayOf(perm))
    }

    /** Closes the cached PFD. Safe to call multiple times. */
    fun closeCurrent() {
        pfd?.let {
            try { it.close() } catch (_: IOException) {}
        }
        pfd = null
        displayName = null
        realPath = null
        pickedUri = null
    }

    override fun onDestroy(owner: LifecycleOwner) {
        closeCurrent()
    }

    private fun onPickedInternal(uri: Uri) {
        closeCurrent()
        try {
            val newPfd = host.contentResolver.openFileDescriptor(uri, "r")
                ?: return
            pfd = newPfd
            pickedUri = uri
            displayName = queryDisplayName(uri) ?: uri.lastPathSegment ?: "(unknown)"
            realPath = resolveRealPath(uri)
            callback?.onPicked(displayName!!, newPfd.fd)
        } catch (_: SecurityException) {
            // surface to caller indirectly: currentFd stays null
        } catch (_: IOException) {
        }
    }

    /**
     * Best-effort recovery of an absolute "/storage/..." path from a SAF
     * URI. Tries, in order:
     *
     *   1. a direct DATA-column query on the URI itself (works for plain
     *      content:// media URIs);
     *   2. for OpenDocument URIs from the media documents provider
     *      ("video:1234"), a MediaStore _id lookup of the DATA column.
     *
     * Returns null when the path can't be recovered (Downloads / cloud
     * providers, or DATA restricted on newer Android) — callers then fall
     * back to the /proc/self/fd path. Never throws.
     */
    private fun resolveRealPath(uri: Uri): String? {
        queryDataColumn(uri, null, null)?.let { return it }

        if (!DocumentsContract.isDocumentUri(host, uri)) return null
        val docId = try { DocumentsContract.getDocumentId(uri) } catch (_: Exception) { return null }
        val parts = docId.split(":", limit = 2)
        val type  = if (parts.size == 2) parts[0] else null
        val id    = parts.last()

        // "primary:Movies/test.mp4" style (external storage documents).
        if (type == "primary") {
            @Suppress("DEPRECATION")
            val root = android.os.Environment.getExternalStorageDirectory().absolutePath
            return "$root/$id"
        }

        val base = when (type) {
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else    -> MediaStore.Files.getContentUri("external")
        }
        val numericId = id.toLongOrNull() ?: return null
        val mediaUri = ContentUris.withAppendedId(base, numericId)
        return queryDataColumn(mediaUri, null, null)
    }

    @Suppress("DEPRECATION")
    private fun queryDataColumn(uri: Uri, sel: String?, args: Array<String>?): String? {
        return try {
            host.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DATA), sel, args, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx >= 0) c.getString(idx)?.takeIf { it.isNotEmpty() } else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        host.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
                                   null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return null
    }
}
