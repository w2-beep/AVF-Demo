package com.example.audio_video_framework_demo.shared

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * The dangerous RUNTIME permissions the demo asks for up-front at app launch
 * ([com.example.audio_video_framework_demo.HomeActivity]) — media read (per-type
 * on Android 13+, legacy storage below), camera and microphone — so the user
 * grants everything ONCE instead of being prompted per-Activity when a feature is
 * first used.
 *
 * Special-access `MANAGE_EXTERNAL_STORAGE` ("All files access") is NOT in
 * [runtime]: it is granted from a Settings page ([openAllFilesAccessSettings]), not
 * the runtime-permission dialog, so it can't be batched into
 * [RequestMultiplePermissions]. The launcher opens it right AFTER the runtime dialog
 * (see HomeActivity).
 */
object AppPermissions {

    /** Every runtime permission we request at launch, resolved for this SDK. */
    val runtime: Array<String>
        get() = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_VIDEO)
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_AUDIO)
            } else {
                @Suppress("DEPRECATION")
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
        }.toTypedArray()

    /** The subset of [runtime] not yet granted — empty when there's nothing to
     *  ask (so the launcher can skip showing the dialog). */
    fun missing(ctx: Context): Array<String> =
        runtime.filter {
            ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()

    /** Whether "All files access" (MANAGE_EXTERNAL_STORAGE) is granted. Always true
     *  below Android 11 (R), where it doesn't exist as a special permission. */
    fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /**
     * Open this app's "All files access" toggle (MANAGE_EXTERNAL_STORAGE). Prefers
     * the app-scoped Settings page; falls back to the global list if the OEM rejects
     * the package-scoped action. No-op below Android 11 (R). Result is ignored — the
     * grant is re-checked lazily via [hasAllFilesAccess] the next time it's needed.
     */
    fun openAllFilesAccessSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${activity.packageName}"),
                )
            )
        } catch (_: Exception) {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }
}
