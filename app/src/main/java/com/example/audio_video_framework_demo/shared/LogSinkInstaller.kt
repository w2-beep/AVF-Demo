package com.example.audio_video_framework_demo.shared

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import com.example.audio_video_framework_demo.NativePlayer
import java.io.File

/**
 * Process-wide log file sink installer for avf.
 *
 * Log file location policy:
 *   * Preferred:  /sdcard/AVF/avf-demo.log
 *                 -> visible to `adb pull /sdcard/AVF/avf-demo.log`
 *                 -> requires MANAGE_EXTERNAL_STORAGE (Android 11+)
 *   * Fallback:   <getExternalFilesDir>/avf-demo.log
 *                 -> /sdcard/Android/data/<pkg>/files/avf-demo.log
 *                 -> no extra permission, but harder to pull on some
 *                    OEM Android 12+ builds.
 *
 * If the preferred path is unwritable we prompt the user to grant
 * "All files access" in Settings, then fall back so logging still works
 * in the meantime.
 *
 * The native side is idempotent: calling [install] more than once with
 * the same path is cheap, and a different path swaps the sink in place.
 * That makes it safe for every activity's onCreate/onResume to call us.
 */
object LogSinkInstaller {

    /**
     * Try to install the avf log sink. Returns the absolute path actually
     * used (preferred or fallback), or null if the native side rejected
     * even the fallback (typically an unwritable parent dir).
     *
     * @param activity   used for Toast + opening Settings.
     * @param silentIfDenied if true, do not toast or open Settings when
     *  MANAGE_EXTERNAL_STORAGE is missing — useful for onResume(),
     *  where we just want to retry quietly after the user comes back
     *  from the Settings page.
     */
    fun install(activity: Activity, silentIfDenied: Boolean = false): String? {
        val preferred = "/sdcard/AVF/avf-demo.log"
        val fallback  = File(activity.getExternalFilesDir(null), "avf-demo.log")
            .absolutePath

        val canUsePreferred =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                Environment.isExternalStorageManager()
            else
                true

        val chosen = if (canUsePreferred) preferred else fallback
        val ok = NativePlayer.installLogSink(chosen)

        if (!canUsePreferred && !silentIfDenied) {
            Toast.makeText(activity,
                "Grant 'All files access' to put logs in /sdcard/AVF/",
                Toast.LENGTH_LONG).show()
            openAllFilesAccessSettings(activity)
        }
        return if (ok) chosen else null
    }

    private fun openAllFilesAccessSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(intent)
        } catch (_: Exception) {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }
}
