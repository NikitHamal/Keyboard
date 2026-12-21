package np.com.nepalikeyboard.ime

import android.os.Build

/**
 * Pure, framework-independent logic for locating an enabled voice IME subtype
 * and executing the API-level-appropriate handoff with picker fallback.
 */
internal object VoiceImeHandoff {

    const val VOICE_MODE: String = "voice"

    /** Lightweight descriptor of an enabled voice subtype target. */
    data class Target<T>(
        val imeId: String,
        val subtype: T,
    )

    /**
     * Finds the first enabled subtype whose mode equals [VOICE_MODE] (case-insensitive),
     * skipping [ownPackageName] when provided.
     */
    fun <I, S> findFirstVoiceTarget(
        enabledImes: List<I>,
        ownPackageName: String?,
        imeIdOf: (I) -> String,
        packageNameOf: (I) -> String?,
        subtypesOf: (I) -> List<S>,
        modeOf: (S) -> String?,
    ): Target<S>? {
        for (imi in enabledImes) {
            if (ownPackageName != null && packageNameOf(imi) == ownPackageName) continue
            val subtypes = subtypesOf(imi)
            for (subtype in subtypes) {
                if (modeOf(subtype).equals(VOICE_MODE, ignoreCase = true)) {
                    return Target(imeId = imeIdOf(imi), subtype = subtype)
                }
            }
        }
        return null
    }

    /**
     * Switches to [target] using the API 28+ `InputMethodService.switchInputMethod(id, subtype)`
     * path or the API 26-27 `InputMethodManager.setInputMethodAndSubtype(token, id, subtype)` path.
     *
     * Any missing target, missing token, or [RuntimeException] falls back to [showPicker].
     * Returns `true` when the direct switch succeeded without throwing, `false` when it fell back.
     */
    fun <S, Tok> switchToVoiceSubtype(
        sdkInt: Int,
        target: Target<S>?,
        windowToken: Tok?,
        switchApi28: (imeId: String, subtype: S) -> Unit,
        switchLegacy: (token: Tok, imeId: String, subtype: S) -> Unit,
        showPicker: () -> Unit,
        onError: (RuntimeException) -> Unit = {},
    ): Boolean {
        if (target == null) {
            showPicker()
            return false
        }
        return try {
            if (sdkInt >= Build.VERSION_CODES.P) {
                switchApi28(target.imeId, target.subtype)
                true
            } else if (windowToken != null) {
                switchLegacy(windowToken, target.imeId, target.subtype)
                true
            } else {
                showPicker()
                false
            }
        } catch (error: RuntimeException) {
            onError(error)
            showPicker()
            false
        }
    }
}
