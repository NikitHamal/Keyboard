package np.com.nepalikeyboard.asr

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/** Outcome of a runtime `RECORD_AUDIO` permission request. */
enum class VoicePermissionResult {
    GRANTED,
    DENIED,
    PERMANENTLY_DENIED,
}

/**
 * Lightweight transparent trampoline activity for requesting `RECORD_AUDIO`
 * from an `InputMethodService` (services cannot invoke `requestPermissions` directly).
 *
 * Reports the outcome via [VoicePermissionBridge] so the keyboard resumes voice
 * typing automatically on grant, offers app settings on permanent denial, or offers
 * the system voice IME fallback.
 */
class VoicePermissionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (hasRecordAudioPermission(this)) {
            VoicePermissionBridge.notifyResult(VoicePermissionResult.GRANTED)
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
            val result = resolvePermissionResult(
                grantResults = grantResults,
                shouldShowRationale = {
                    ActivityCompat.shouldShowRequestPermissionRationale(
                        this,
                        Manifest.permission.RECORD_AUDIO,
                    )
                },
            )
            VoicePermissionBridge.notifyResult(result)
        }
        finish()
    }

    companion object {
        private const val REQUEST_CODE_RECORD_AUDIO = 4207

        internal fun resolvePermissionResult(
            grantResults: IntArray,
            shouldShowRationale: () -> Boolean,
        ): VoicePermissionResult = when {
            grantResults.isEmpty() -> VoicePermissionResult.DENIED
            grantResults[0] == PackageManager.PERMISSION_GRANTED -> VoicePermissionResult.GRANTED
            grantResults[0] == PackageManager.PERMISSION_DENIED && !shouldShowRationale() ->
                VoicePermissionResult.PERMANENTLY_DENIED
            else -> VoicePermissionResult.DENIED
        }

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
