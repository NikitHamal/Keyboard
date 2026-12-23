package np.com.nepalikeyboard.ime

import android.view.inputmethod.InputConnection
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyKind
import np.com.nepalikeyboard.settings.SandboxController
import np.com.nepalikeyboard.util.EmojiCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiSearchControllerTest {

    private class FakeEditorHost(
        var descriptor: EditorDescriptor = EditorDescriptor.Text,
    ) : ImeHost {
        var composingText: String = ""
        val committed = StringBuilder()
        var performEditorActionCalls = 0

        val ic: InputConnection = Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setComposingText" -> {
                    composingText = (args?.get(0) as? CharSequence)?.toString().orEmpty()
                    true
                }
                "finishComposingText" -> {
                    if (composingText.isNotEmpty()) {
                        committed.append(composingText)
                        composingText = ""
                    }
                    true
                }
                "commitText" -> {
                    val text = (args?.get(0) as? CharSequence)?.toString().orEmpty()
                    composingText = ""
                    committed.append(text)
                    true
                }
                "deleteSurroundingText" -> {
                    val before = (args?.get(0) as? Int) ?: 0
                    if (before > 0) {
                        if (composingText.isNotEmpty()) {
                            committed.append(composingText)
                            composingText = ""
                        }
                        val count = before.coerceAtMost(committed.length)
                        committed.delete(committed.length - count, committed.length)
                    }
                    true
                }
                "getTextBeforeCursor" -> {
                    val requested = (args?.get(0) as? Int) ?: 64
                    val full = committed.toString() + composingText
                    if (full.length <= requested) full else full.substring(full.length - requested)
                }
                "getTextAfterCursor" -> ""
                "beginBatchEdit", "endBatchEdit" -> true
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as InputConnection

        override val inputConnection: InputConnection get() = ic
        override val editorDescriptor: EditorDescriptor get() = descriptor
        override fun performEditorAction() {
            performEditorActionCalls++
        }
        override fun hideInputView() = Unit
        override fun openSettings() = Unit
        override fun applyKeyboardHeightScale(scale: Float) = Unit
        override fun switchToNextInputMethod() = Unit

        fun text(): String = committed.toString() + composingText
    }

    private fun charKey(text: String) = KeyDef(id = text.hashCode(), label = text, output = text, kind = KeyKind.CHARACTER)
    private fun spaceKey() = KeyDef(id = 1, label = " ", output = " ", kind = KeyKind.SPACE)
    private fun backspaceKey() = KeyDef(id = 2, label = "", output = "", kind = KeyKind.BACKSPACE)
    private fun enterKey() = KeyDef(id = 3, label = "Enter", output = "\n", kind = KeyKind.ENTER)
    private fun layoutSwitchKey() = KeyDef(id = 4, label = "EN", output = "", kind = KeyKind.LAYOUT_SWITCH)

    // -----------------------------------------------------------------------
    // EmojiCatalog bilingual search sanity
    // -----------------------------------------------------------------------

    @Test
    fun emojiCatalogFindsHeartForEnglishLoveAndNepaliMaya() {
        val en = EmojiCatalog.search("love")
        val ne = EmojiCatalog.search("माया")
        assertTrue("Expected ❤️ in English 'love' search", en.any { it.emoji == "❤️" })
        assertTrue("Expected ❤️ in Nepali 'माया' search", ne.any { it.emoji == "❤️" })
    }

    // -----------------------------------------------------------------------
    // KeyboardController tests
    // -----------------------------------------------------------------------

    @Test
    fun keyboardControllerRoutesEnglishAndNepaliKeystrokesIntoEmojiQueryWithoutTouchingEditor() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = FakeEditorHost()
            val runtime = ImeRuntime.createForTesting(scope)
            val controller = KeyboardController(host = host, runtime = runtime, scope = scope)

            controller.onPanelRequested(ImePanel.EMOJI)
            assertEquals(ImePanel.EMOJI, controller.state.value.panel)
            assertFalse(controller.state.value.emojiSearchActive)

            controller.onEmojiSearchActiveChanged(true)
            assertTrue(controller.state.value.emojiSearchActive)
            assertEquals(ImePanel.EMOJI, controller.state.value.panel)

            // Type "love" -> routed to emojiQuery, NOT InputConnection or LearningRepository
            for (ch in listOf("l", "o", "v", "e")) {
                controller.onKeyReleased(charKey(ch))
            }
            assertEquals("love", controller.state.value.emojiQuery)
            assertEquals("", host.text())
            assertEquals(0, runtime.learning.hitCount("love"))

            // Space routes into emojiQuery
            controller.onKeyReleased(spaceKey())
            assertEquals("love ", controller.state.value.emojiQuery)
            assertEquals("", host.text())

            // Tap emoji result -> commits ONLY the chosen emoji
            controller.onEmojiSelected("❤️")
            assertEquals("❤️", host.text())
            assertTrue(controller.state.value.emojiSearchActive)

            // Clear button empties emojiQuery without closing search mode
            controller.onEmojiQueryChanged("")
            assertEquals("", controller.state.value.emojiQuery)
            assertTrue(controller.state.value.emojiSearchActive)

            // Switch script to Nepali (NATIVE) while keeping inline search active
            controller.onModeSelected(KeyboardMode.NATIVE)
            assertEquals(KeyboardMode.NATIVE, controller.state.value.mode)
            assertEquals(ImePanel.EMOJI, controller.state.value.panel)
            assertTrue(controller.state.value.emojiSearchActive)

            // Type Nepali keyword "माया"
            for (ch in listOf("म", "ा", "य", "ा")) {
                controller.onKeyReleased(charKey(ch))
            }
            assertEquals("माया", controller.state.value.emojiQuery)
            assertEquals("❤️", host.text())

            // Script toggle button keeps inline search active
            controller.onKeyReleased(layoutSwitchKey())
            assertEquals(ImePanel.EMOJI, controller.state.value.panel)
            assertTrue(controller.state.value.emojiSearchActive)
            assertEquals("माया", controller.state.value.emojiQuery)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun keyboardControllerBackspaceInSearchModeEditsQueryAndBrowseBackspaceDeletesEmojiFromEditor() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = FakeEditorHost()
            val runtime = ImeRuntime.createForTesting(scope)
            val controller = KeyboardController(host = host, runtime = runtime, scope = scope)

            // Seed host editor with a surrogate-pair emoji
            controller.onPanelRequested(ImePanel.EMOJI)
            controller.onEmojiSelected("😀")
            assertEquals("😀", host.text())

            // Enter search mode and type "hi"
            controller.onEmojiSearchActiveChanged(true)
            controller.onKeyReleased(charKey("h"))
            controller.onKeyReleased(charKey("i"))
            assertEquals("hi", controller.state.value.emojiQuery)

            // On-screen Backspace removes 'i' from emojiQuery, NOT from host editor
            controller.onKeyPressed(backspaceKey())
            assertEquals("h", controller.state.value.emojiQuery)
            assertEquals("😀", host.text())

            // Hardware KEYCODE_DEL removes 'h' from emojiQuery
            controller.hardwareBackspace()
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals("😀", host.text())

            // Backspace on empty query in search mode does NOT delete from host editor
            controller.onKeyPressed(backspaceKey())
            controller.hardwareBackspace()
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals("😀", host.text())

            // Exit search mode to browse mode; header Backspace deletes the emoji from host editor
            controller.onEmojiSearchActiveChanged(false)
            assertFalse(controller.state.value.emojiSearchActive)
            controller.onEmojiBackspaceRequested()
            assertEquals("", host.text())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun keyboardControllerResetsEmojiSearchOnBackEnterPanelSwitchEditorChangeAndHide() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = FakeEditorHost()
            val runtime = ImeRuntime.createForTesting(scope)
            val controller = KeyboardController(host = host, runtime = runtime, scope = scope)

            // 1. Reset on search back button
            controller.onEmojiSearchActiveChanged(true)
            controller.onKeyReleased(charKey("a"))
            controller.onEmojiSearchActiveChanged(false)
            assertFalse(controller.state.value.emojiSearchActive)
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals(ImePanel.EMOJI, controller.state.value.panel)

            // 2. Reset on Enter (without inserting newline or calling performEditorAction)
            controller.onEmojiSearchActiveChanged(true)
            controller.onKeyReleased(charKey("b"))
            controller.onKeyReleased(enterKey())
            assertFalse(controller.state.value.emojiSearchActive)
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals("", host.text())
            assertEquals(0, host.performEditorActionCalls)

            // 3. Reset on hardware Enter
            controller.onEmojiSearchActiveChanged(true)
            controller.onKeyReleased(charKey("c"))
            controller.hardwareEnter()
            assertFalse(controller.state.value.emojiSearchActive)
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals("", host.text())

            // 4. Reset on panel switch
            controller.onEmojiSearchActiveChanged(true)
            controller.onKeyReleased(charKey("d"))
            controller.onPanelRequested(ImePanel.CLIPBOARD)
            assertFalse(controller.state.value.emojiSearchActive)
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals(ImePanel.CLIPBOARD, controller.state.value.panel)

            // 5. Reset on editorChanged
            controller.onEmojiSearchActiveChanged(true)
            controller.onKeyReleased(charKey("e"))
            controller.editorChanged()
            assertFalse(controller.state.value.emojiSearchActive)
            assertEquals("", controller.state.value.emojiQuery)

            // 6. Reset on onInputViewHidden
            controller.onEmojiSearchActiveChanged(true)
            controller.onKeyReleased(charKey("f"))
            controller.onInputViewHidden()
            assertFalse(controller.state.value.emojiSearchActive)
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals(ImePanel.NONE, controller.state.value.panel)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun keyboardControllerSecureFieldNeverSendsQueryOrRecordsRecents() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = FakeEditorHost(descriptor = EditorDescriptor.Text.copy(sensitive = true))
            val runtime = ImeRuntime.createForTesting(scope)
            val controller = KeyboardController(host = host, runtime = runtime, scope = scope)

            controller.onEmojiSearchActiveChanged(true)
            for (ch in listOf("l", "o", "v", "e")) {
                controller.onKeyReleased(charKey(ch))
            }
            assertEquals("love", controller.state.value.emojiQuery)
            assertEquals("", host.text())
            assertEquals(0, runtime.learning.hitCount("love"))

            controller.onEmojiSelected("❤️")
            assertEquals("❤️", host.text())
            assertTrue("Sensitive field must not record emoji recents", runtime.emoji.recents.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    // -----------------------------------------------------------------------
    // SandboxController tests
    // -----------------------------------------------------------------------

    @Test
    fun sandboxControllerRoutesKeystrokesHandlesBackspaceAndResetsState() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val runtime = ImeRuntime.createForTesting(scope)
            val controller = SandboxController(runtime = runtime, scope = scope)

            controller.onPanelRequested(ImePanel.EMOJI)
            controller.onEmojiSearchActiveChanged(true)
            assertTrue(controller.state.value.emojiSearchActive)
            assertEquals(ImePanel.EMOJI, controller.state.value.panel)

            // Type "love" -> routed to emojiQuery, NOT sandbox text buffer
            for (ch in listOf("l", "o", "v", "e")) {
                controller.onKeyReleased(charKey(ch))
            }
            assertEquals("love", controller.state.value.emojiQuery)
            assertEquals("", controller.sandbox.value.text)

            // Space routes into emojiQuery
            controller.onKeyReleased(spaceKey())
            assertEquals("love ", controller.state.value.emojiQuery)
            assertEquals("", controller.sandbox.value.text)

            // Backspace deletes from emojiQuery
            controller.onKeyPressed(backspaceKey())
            assertEquals("love", controller.state.value.emojiQuery)

            // Clear button empties query while staying in search mode
            controller.onEmojiQueryChanged("")
            assertEquals("", controller.state.value.emojiQuery)
            assertTrue(controller.state.value.emojiSearchActive)

            // Script switch preserves emoji search mode
            controller.onModeSelected(KeyboardMode.NATIVE)
            assertTrue(controller.state.value.emojiSearchActive)
            assertEquals(ImePanel.EMOJI, controller.state.value.panel)
            for (ch in listOf("म", "ा", "य", "ा")) {
                controller.onKeyReleased(charKey(ch))
            }
            assertEquals("माया", controller.state.value.emojiQuery)

            // Selecting an emoji inserts only the emoji into sandbox buffer
            controller.onEmojiSelected("❤️")
            assertEquals("❤️", controller.sandbox.value.text)

            // Enter exits search mode and clears query without adding newline
            controller.onKeyReleased(enterKey())
            assertFalse(controller.state.value.emojiSearchActive)
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals("❤️", controller.sandbox.value.text)

            // Browse-mode Backspace deletes the emoji from sandbox buffer
            controller.onEmojiBackspaceRequested()
            assertEquals("", controller.sandbox.value.text)

            // Panel close resets search state
            controller.onEmojiSearchActiveChanged(true)
            controller.onKeyReleased(charKey("x"))
            controller.onPanelRequested(ImePanel.EMOJI)
            assertFalse(controller.state.value.emojiSearchActive)
            assertEquals("", controller.state.value.emojiQuery)
            assertEquals(ImePanel.NONE, controller.state.value.panel)
        } finally {
            scope.cancel()
        }
    }
}
