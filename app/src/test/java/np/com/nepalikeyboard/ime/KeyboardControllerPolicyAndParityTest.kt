package np.com.nepalikeyboard.ime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import np.com.nepalikeyboard.data.ClipboardEntry
import np.com.nepalikeyboard.data.OneHandedSide
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.engine.Lexicon
import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyKind
import np.com.nepalikeyboard.settings.SandboxEditorTarget
import np.com.nepalikeyboard.tlm.HybridEngine
import np.com.nepalikeyboard.tlm.TextTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardControllerPolicyAndParityTest {

    private class FakeCandidateSource : CandidateSource {
        override fun submitRoman(
            generation: Long,
            buffer: String,
            previousWord: String?,
            devanagariDigits: Boolean,
            leftContext: String,
            smartUtilitiesEnabled: Boolean,
        ) = Unit

        override fun submitPrediction(
            generation: Long,
            previousWord: String?,
            devanagariPrefix: String?,
            devanagariDigits: Boolean,
            leftContext: String,
            smartUtilitiesEnabled: Boolean,
        ) = Unit
        override fun isFinal(generation: Long): Boolean = true
        override fun awaitPublished(generation: Long, timeoutMs: Long): List<Candidate>? = null
    }

    private class FakeControllerRuntime(
        initialSettings: SettingsSnapshot = SettingsSnapshot.Default,
    ) : ControllerRuntime {
        val settingsFlow = MutableStateFlow(initialSettings)
        override val settingsState: StateFlow<SettingsSnapshot> = settingsFlow
        override val clipboardEntries: StateFlow<List<ClipboardEntry>> = MutableStateFlow(emptyList())
        override val emojiRecents: StateFlow<List<String>> = MutableStateFlow(emptyList())
        override val lexiconReady: StateFlow<Boolean> = MutableStateFlow(false)
        override val tlmReady: StateFlow<Boolean> = MutableStateFlow(false)
        override val lexicon: Lexicon? = null
        override val tlm: HybridEngine? = null

        var recordWordCalls = 0
        var addPersonalWordCalls = 0
        var recordBigramCalls = 0
        var recordLatinSelectionCalls = 0
        var demoteLatinSelectionCalls = 0
        var recordRomanPickCalls = 0
        var flushLearningCalls = 0
        var recordEmojiCalls = 0
        var startClipboardObservationCalls = 0
        var setOneHandedCalls = 0
        val persistedHeights = mutableListOf<Float>()

        override fun ensureLexicon() = Unit
        override fun ensureTlm() = Unit
        override fun textTools(): TextTools? = null
        override fun createCandidateSource(scope: CoroutineScope, callback: CandidateEngine.Callback): CandidateSource =
            FakeCandidateSource()

        override suspend fun setOneHanded(side: OneHandedSide) {
            setOneHandedCalls++
        }

        override suspend fun setKeyboardHeightScale(scale: Float) {
            persistedHeights += scale
        }

        override fun recordWord(word: String, roman: String) {
            recordWordCalls++
        }

        override fun addPersonalWord(word: String, roman: String) {
            addPersonalWordCalls++
        }

        override fun recordBigram(first: String, second: String) {
            recordBigramCalls++
        }

        override fun recordLatinSelection(roman: String) {
            recordLatinSelectionCalls++
        }

        override fun demoteLatinSelection(roman: String) {
            demoteLatinSelectionCalls++
        }

        override fun recordRomanPick(roman: String, word: String): Boolean {
            recordRomanPickCalls++
            return true
        }

        override suspend fun flushLearning() {
            flushLearningCalls++
        }

        override fun recordEmoji(emoji: String) {
            recordEmojiCalls++
        }

        override fun clearEmojiRecents() = Unit

        override fun startClipboardObservation() {
            startClipboardObservationCalls++
        }

        override fun stopClipboardObservation() = Unit
        override fun removeClipboardEntry(entry: ClipboardEntry) = Unit
        override fun togglePinClipboardEntry(entry: ClipboardEntry) = Unit
        override fun clearClipboard() = Unit
    }

    private class SpyTarget(
        private val delegate: SandboxEditorTarget = SandboxEditorTarget(),
    ) : EditorTarget by delegate {
        val appliedHeights = mutableListOf<Float>()
        var openSettingsCalls = 0

        val text: String get() = delegate.sandbox.value.text

        override fun applyKeyboardHeightScale(scale: Float) {
            appliedHeights += scale
        }

        override fun openSettings() {
            openSettingsCalls++
        }
    }

    private fun charKey(ch: String) = KeyDef(id = ch.hashCode(), label = ch, output = ch, kind = KeyKind.CHARACTER)
    private fun spaceKey() = KeyDef(id = 1, label = " ", output = " ", kind = KeyKind.SPACE)
    private fun periodKey() = KeyDef(id = 2, label = ".", output = ".", kind = KeyKind.PERIOD)
    private fun settingsKey() = KeyDef(id = 3, label = "", output = "", kind = KeyKind.SETTINGS)
    private fun enterKey() = KeyDef(id = 4, label = "\n", output = "\n", kind = KeyKind.ENTER)
    private fun backspaceKey() = KeyDef(id = 5, label = "⌫", output = "", kind = KeyKind.BACKSPACE)
    private fun commaKey() = KeyDef(id = 6, label = ",", output = ",", kind = KeyKind.COMMA)

    private fun typeWordAndSpace(controller: KeyboardController, word: String) {
        for (c in word) controller.onKeyReleased(charKey(c.toString()))
        controller.onKeyReleased(spaceKey())
    }

    @Test
    fun sandboxPolicyBlocksAllRetentionAndPersistenceSideEffects() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val runtime = FakeControllerRuntime(
                initialSettings = SettingsSnapshot.Default.copy(clipboardEnabled = true),
            )
            val target = SandboxEditorTarget()
            val controller = KeyboardController(
                target = target,
                runtime = runtime,
                scope = scope,
                policy = ControllerPolicy.Sandbox,
            )

            controller.onInputViewShown()
            typeWordAndSpace(controller, "namaste")
            typeWordAndSpace(controller, "nepal")
            for (c in "docker") controller.onKeyReleased(charKey(c.toString()))
            controller.onCandidateSelected(Candidate(text = "docker", kind = CandidateKind.LITERAL))
            controller.onCandidateSelected(Candidate(text = "काठमाडौं", kind = CandidateKind.LEXICAL))
            controller.onEmojiSelected("🙏")
            controller.onOneHandedChanged(OneHandedSide.LEFT)
            controller.onInputViewHidden()
            controller.editorFinished()

            assertEquals(0, runtime.recordWordCalls)
            assertEquals(0, runtime.addPersonalWordCalls)
            assertEquals(0, runtime.recordBigramCalls)
            assertEquals(0, runtime.recordLatinSelectionCalls)
            assertEquals(0, runtime.demoteLatinSelectionCalls)
            assertEquals(0, runtime.recordRomanPickCalls)
            assertEquals(0, runtime.flushLearningCalls)
            assertEquals(0, runtime.recordEmojiCalls)
            assertEquals(0, runtime.startClipboardObservationCalls)
            assertEquals(0, runtime.setOneHandedCalls)
            // One-handed still updates in-memory UI state.
            assertEquals(OneHandedSide.LEFT, controller.state.value.oneHanded)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun livePolicyRecordsLearningEmojiClipboardAndOneHanded() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val runtime = FakeControllerRuntime(
                initialSettings = SettingsSnapshot.Default.copy(clipboardEnabled = true),
            )
            val target = SpyTarget()
            val controller = KeyboardController(
                target = target,
                runtime = runtime,
                scope = scope,
                policy = ControllerPolicy.Live,
            )

            controller.onInputViewShown()
            typeWordAndSpace(controller, "namaste")
            typeWordAndSpace(controller, "nepal")
            controller.onEmojiSelected("🙏")
            controller.onOneHandedChanged(OneHandedSide.RIGHT)
            controller.onInputViewHidden()

            assertTrue(runtime.recordWordCalls >= 2)
            assertTrue(runtime.recordBigramCalls >= 1)
            assertEquals(1, runtime.recordEmojiCalls)
            assertEquals(1, runtime.startClipboardObservationCalls)
            assertEquals(1, runtime.setOneHandedCalls)
            assertTrue(runtime.flushLearningCalls >= 1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sandboxAutoCorrectReflectsSettingsSnapshot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val runtime = FakeControllerRuntime(
                initialSettings = SettingsSnapshot.Default.copy(autoCorrect = true),
            )
            val controller = KeyboardController(
                target = SandboxEditorTarget(),
                runtime = runtime,
                scope = scope,
                policy = ControllerPolicy.Sandbox,
            )

            assertTrue(controller.state.value.autoCorrect)

            runtime.settingsFlow.value = runtime.settingsFlow.value.copy(autoCorrect = false)
            assertFalse(controller.state.value.autoCorrect)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sandboxHeightRequestsClampAndDebounce220ms() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val runtime = FakeControllerRuntime()
            val target = SpyTarget()
            val controller = KeyboardController(
                target = target,
                runtime = runtime,
                scope = scope,
                policy = ControllerPolicy.Sandbox,
            )

            controller.onKeyboardHeightRequested(0.2f)
            controller.onKeyboardHeightRequested(2.4f)
            controller.onKeyboardHeightRequested(1.25f)

            assertEquals(listOf(0.7f, 1.6f, 1.25f), target.appliedHeights)
            // Must not persist immediately before debounce expires.
            assertTrue(runtime.persistedHeights.isEmpty())

            delay(300L)
            assertEquals(listOf(1.25f), runtime.persistedHeights)

            // Verify clamped persistence at upper bound.
            controller.onKeyboardHeightRequested(5.0f)
            delay(300L)
            assertEquals(listOf(1.25f, 1.6f), runtime.persistedHeights)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sandboxPunctuationAppliesDigitOnlyEmailAndDandaRules() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            // 1. Standard Nepali word + period -> danda + undo '.' chip.
            val target = SandboxEditorTarget()
            val controller = KeyboardController(
                target = target,
                runtime = FakeControllerRuntime(),
                scope = scope,
                policy = ControllerPolicy.Sandbox,
            )
            for (c in "namaste") controller.onKeyReleased(charKey(c.toString()))
            controller.onKeyReleased(periodKey())
            assertEquals("नमस्ते।", target.sandbox.value.text)
            assertTrue(controller.state.value.candidates.any { it.text == "." && it.hint == "।" })

            // 2. Digit-only buffer + period -> ASCII '.' (not danda).
            target.clear()
            controller.clearSession()
            target.typeRoman("123")
            controller.onKeyReleased(periodKey())
            assertEquals("123.", target.sandbox.value.text)

            // 3. EMAIL editor descriptor -> ASCII '.' (not danda).
            val emailTarget = SandboxEditorTarget(
                editorDescriptor = EditorDescriptor.Text.copy(kind = EditorKind.EMAIL),
            )
            val emailController = KeyboardController(
                target = emailTarget,
                runtime = FakeControllerRuntime(),
                scope = scope,
                policy = ControllerPolicy.Sandbox,
            )
            for (c in "user") emailController.onKeyReleased(charKey(c.toString()))
            emailController.onKeyReleased(periodKey())
            assertTrue(emailTarget.sandbox.value.text.endsWith("."))
            assertFalse(emailTarget.sandbox.value.text.endsWith("।"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun settingsKeyOpensLayoutPanelInSandboxAndHostSettingsInLive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val sandboxTarget = SpyTarget()
            val sandboxController = KeyboardController(
                target = sandboxTarget,
                runtime = FakeControllerRuntime(),
                scope = scope,
                policy = ControllerPolicy.Sandbox,
            )
            sandboxController.onKeyReleased(settingsKey())
            assertEquals(ImePanel.LAYOUT, sandboxController.state.value.panel)
            assertEquals(0, sandboxTarget.openSettingsCalls)

            val liveTarget = SpyTarget()
            val liveController = KeyboardController(
                target = liveTarget,
                runtime = FakeControllerRuntime(),
                scope = scope,
                policy = ControllerPolicy.Live,
            )
            liveController.onKeyReleased(settingsKey())
            assertEquals(ImePanel.NONE, liveController.state.value.panel)
            assertEquals(1, liveTarget.openSettingsCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun spaceAndSuggestionOnlyTransliterationPreservesLiteralOnEnter() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val target = SandboxEditorTarget()
            val controller = KeyboardController(
                target = target,
                runtime = FakeControllerRuntime(),
                scope = scope,
                policy = ControllerPolicy.Sandbox,
            )

            // Typing keeps literal Roman in composing field while preview shows Devanagari.
            for (c in "namaste") controller.onKeyReleased(charKey(c.toString()))
            assertEquals("namaste", target.composingFieldText(""))
            assertEquals("नमस्ते", controller.state.value.composingPreview)

            // Enter commits literal Roman without transliterating (d6f958a).
            controller.onKeyReleased(enterKey())
            assertEquals("namaste\n", target.sandbox.value.text)

            // Space commits transliterated Devanagari + space.
            typeWordAndSpace(controller, "namaste")
            assertEquals("namaste\nनमस्ते ", target.sandbox.value.text)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun punctuationCommitAndBackspaceRetypeWholeWordTrackingWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val target = SandboxEditorTarget()
            val controller = KeyboardController(
                target = target,
                runtime = FakeControllerRuntime(),
                scope = scope,
                policy = ControllerPolicy.Sandbox,
            )

            // Comma commits transliterated word + comma (f8cf79f).
            for (c in "namaste") controller.onKeyReleased(charKey(c.toString()))
            controller.onKeyReleased(commaKey())
            assertEquals("नमस्ते,", target.sandbox.value.text)

            // Backspacing into a committed ASCII word reopens the whole word for transliteration (f8cf79f).
            target.clear()
            controller.clearSession()
            target.commitText("namastx")
            controller.onKeyPressed(backspaceKey())
            assertTrue(target.hasRomanInput)
            assertEquals("namast", target.romanText())
            controller.onKeyReleased(charKey("e"))
            controller.onKeyReleased(spaceKey())
            assertEquals("नमस्ते ", target.sandbox.value.text)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun swipeDeleteUndoAndUtilityChipWorkThroughEditorTarget() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val runtime = FakeControllerRuntime()
            val target = SandboxEditorTarget()
            val controller = KeyboardController(
                target = target,
                runtime = runtime,
                scope = scope,
                policy = ControllerPolicy.Live,
            )

            // Swipe-delete populates Undo chip and onUndoRequested restores deleted text (#10).
            target.commitText("hello world")
            controller.onSwipeDelete(1)
            assertEquals("hello ", target.sandbox.value.text)
            assertEquals(UndoKind.SWIPE_DELETE, controller.state.value.undo?.kind)
            controller.onUndoRequested()
            assertEquals("hello world", target.sandbox.value.text)
            assertEquals(null, controller.state.value.undo)

            // Utility chip replaces matched trigger span atomically without learning (#17).
            target.clear()
            controller.clearSession()
            target.commitText("100")
            controller.onCandidateSelected(
                Candidate(
                    text = "एक सय",
                    kind = CandidateKind.UTILITY,
                    replaceLeftChars = 3,
                ),
            )
            assertEquals("एक सय ", target.sandbox.value.text)
            assertEquals(0, runtime.recordWordCalls)
        } finally {
            scope.cancel()
        }
    }
}
