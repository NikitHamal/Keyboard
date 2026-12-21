package np.com.nepalikeyboard.settings

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import np.com.nepalikeyboard.ime.ControllerPolicy
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ime.KeyboardController

/**
 * Thin adapter wiring [TypingScreen] to the shared [KeyboardController] backed by
 * [SandboxEditorTarget] and [ControllerPolicy.Sandbox].
 */
class SandboxController private constructor(
    private val target: SandboxEditorTarget,
    private val controller: KeyboardController,
) : KeyboardActionSink by controller {

    constructor(context: Context, scope: CoroutineScope) : this(
        target = SandboxEditorTarget(),
        runtime = ImeRuntime.get(context),
        scope = scope,
    )

    private constructor(
        target: SandboxEditorTarget,
        runtime: ImeRuntime,
        scope: CoroutineScope,
    ) : this(
        target = target,
        controller = KeyboardController(
            target = target,
            runtime = runtime,
            scope = scope,
            policy = ControllerPolicy.Sandbox,
        ),
    )

    val state: StateFlow<ImeUiState> get() = controller.state
    val sandbox: StateFlow<SandboxState> get() = target.sandbox

    /** Drops the ephemeral buffer and resets transient controller state. */
    fun clear() {
        target.clear()
        controller.clearSession()
    }
}
