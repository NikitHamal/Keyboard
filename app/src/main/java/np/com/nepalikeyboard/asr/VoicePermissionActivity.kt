package np.com.nepalikeyboard.asr

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import np.com.nepalikeyboard.util.KeyboardLog

data class VoicePermissionResult(
    val granted: Boolean,
    val permanentlyDenied: Boolean = false,
)

/**
 * Lightweight transparent trampoline activity for requesting `RECORD_AUDIO`
 * from an `InputMethodService` (services cannot invoke `requestPermissions` directly).
 *
 * Persists a prompt flag and checks [ActivityCompat.shouldShowRequestPermissionRationale]
 * so permanent denial on Android 11+ can be reported back to the IME for an App Settings
 * recovery action instead of looping silently.
 */
class VoicePermissionActivity : Activity() {

    private var requestedBefore: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (hasRecordAudioPermission(this)) {
            VoicePermissionBridge.notifyResult(VoicePermissionResult(granted = true))
            finish()
            return
        }
        requestedBefore = wasPreviouslyRequested(this)
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            REQUEST_CODE_RECORD_AUDIO,
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_RECORD_AUDIO) {
            markRequested(this)
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            val permanentlyDenied = if (granted) {
                false
            } else {
                val showRationale = ActivityCompat.shouldShowRequestPermissionRationale(
                    this,
                    Manifest.permission.RECORD_AUDIO,
                )
                isPermanentlyDenied(
                    granted = false,
                    requestedBefore = requestedBefore,
                    shouldShowRationale = showRationale,
                )
            }
            VoicePermissionBridge.notifyResult(
                VoicePermissionResult(
                    granted = granted,
                    permanentlyDenied = permanentlyDenied,
                ),
            )
        }
        finish()
    }

    companion object {
        private const val REQUEST_CODE_RECORD_AUDIO = 4207
        private const val PREFS_NAME = "voice_permission_prefs"
        private const val KEY_RECORD_AUDIO_REQUESTED = "record_audio_requested"

        fun hasRecordAudioPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

        internal fun wasPreviouslyRequested(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_RECORD_AUDIO_REQUESTED, false)

        internal fun markRequested(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_RECORD_AUDIO_REQUESTED, true)
                .apply()
        }

        internal fun isPermanentlyDenied(
            granted: Boolean,
            requestedBefore: Boolean,
            shouldShowRationale: Boolean,
        ): Boolean = !granted && requestedBefore && !shouldShowRationale

        fun launch(context: Context) {
            val intent = Intent(context, VoicePermissionActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
            }
            context.startActivity(intent)
        }

        fun openAppSettings(context: Context) {
            try {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (error: RuntimeException) {
                KeyboardLog.w("Unable to open app settings: ${error.message}")
            }
        }
    }
}

/**
 * In-process callback bridge between [VoicePermissionActivity] and the active IME controller.
 */
object VoicePermissionBridge {
    @Volatile
    private var pendingCallback: ((VoicePermissionResult) -> Unit)? = null

    fun setListener(callback: ((VoicePermissionResult) -> Unit)?) {
        pendingCallback = callback
    }

    fun notifyResult(result: VoicePermissionResult) {
        val cb = pendingCallback
        pendingCallback = null
        cb?.invoke(result)
    }
}
