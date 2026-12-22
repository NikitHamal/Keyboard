package np.com.nepalikeyboard.asr

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Lightweight transparent trampoline activity for requesting `RECORD_AUDIO`
 * from an `InputMethodService` (services cannot invoke `requestPermissions` directly).
 *
 * Reports the outcome via [VoicePermissionBridge] so the keyboard resumes voice
 * typing automatically on grant, or offers the system voice IME fallback on denial.
 */
class VoicePermissionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (hasRecordAudioPermission(this)) {
            VoicePermissionBridge.notifyResult(granted = true)
            finish()
            return
        }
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
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            VoicePermissionBridge.notifyResult(granted = granted)
        }
        finish()
    }

    companion object {
        private const val REQUEST_CODE_RECORD_AUDIO = 4207

        fun hasRecordAudioPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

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
    }
}

/**
 * In-process callback bridge between [VoicePermissionActivity] and the active IME controller.
 */
object VoicePermissionBridge {
    @Volatile
    private var pendingCallback: ((Boolean) -> Unit)? = null

    fun setListener(callback: ((Boolean) -> Unit)?) {
        pendingCallback = callback
    }

    fun notifyResult(granted: Boolean) {
        val cb = pendingCallback
        pendingCallback = null
        cb?.invoke(granted)
    }
}
