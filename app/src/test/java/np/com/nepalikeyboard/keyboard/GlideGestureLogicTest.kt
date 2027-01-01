package np.com.nepalikeyboard.keyboard

import android.view.inputmethod.InputConnection
import java.lang.reflect.Proxy
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.ime.CompositionController
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.ImeHost
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.ime.UndoKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlideGestureLogicTest {

    @Test
    fun isGlideLayout_enablesOnlyEnglishAndRomanLayouts() {
        assertTrue(isGlideLayout(LayoutId.ENGLISH))
        assertTrue(isGlideLayout(LayoutId.ROMAN))

        assertFalse(isGlideLayout(LayoutId.DEVANAGARI))
        assertFalse(isGlideLayout(LayoutId.DEVANAGARI_ALT))
        assertFalse(isGlideLayout(LayoutId.SYMBOLS))
        assertFalse(isGlideLayout(LayoutId.SYMBOLS_ALT))
        assertFalse(isGlideLayout(LayoutId.NUMERIC))
        assertFalse(isGlideLayout(LayoutId.PHONE))
    }

    @Test
    fun isGlideStartKey_matchesOnlyAsciiLetterKeys() {
        val english = LayoutCatalog.resolve(LayoutId.ENGLISH, numberRow = true)
        val letterH = english.keys.first { it.output == "h" }
        val digit1 = english.keys.first { it.output == "1" }
        val space = english.keys.first { it.kind == KeyKind.SPACE }
        val backspace = english.keys.first { it.kind == KeyKind.BACKSPACE }
        val shift = english.keys.first { it.kind == KeyKind.SHIFT }
        val symbols = english.keys.first { it.kind == KeyKind.SYMBOLS }
        val enter = english.keys.first { it.kind == KeyKind.ENTER }
        val comma = english.keys.first { it.kind == KeyKind.COMMA }
        val period = english.keys.first { it.kind == KeyKind.PERIOD }

        assertTrue(isGlideStartKey(letterH))
        assertFalse(isGlideStartKey(digit1))
        assertFalse(isGlideStartKey(space))
        assertFalse(isGlideStartKey(backspace))
        assertFalse(isGlideStartKey(shift))
        assertFalse(isGlideStartKey(symbols))
        assertFalse(isGlideStartKey(enter))
        assertFalse(isGlideStartKey(comma))
        assertFalse(isGlideStartKey(period))

        val devanagari = LayoutCatalog.resolve(LayoutId.DEVANAGARI)
        val devKey = devanagari.keys.first { it.kind == KeyKind.CHARACTER }
        assertFalse(isGlideStartKey(devKey))
    }

    @Test
    fun interactionState_buffersPrimitiveGlidePointsAndDecimatesPastCapacity() {
        val state = KeyboardInteractionState()
        assertFalse(state.glideActive)
        assertEquals(0, state.glidePointCount)

        state.startGlidePath(10f, 20f)
        state.glideActive = true
        assertTrue(state.glideActive)
        assertEquals(1, state.glidePointCount)
        assertEquals(10f, state.glideXs[0], 0.001f)
        assertEquals(20f, state.glideYs[0], 0.001f)

        // Appending more than MAX_GLIDE_POINTS decimates in place without throwing or overflowing.
        for (i in 1..200) {
            state.appendGlidePoint(10f + i * 2f, 20f + i.toFloat(), minStepPx = 0f)
        }
        assertTrue(state.glidePointCount in 2..KeyboardInteractionState.MAX_GLIDE_POINTS)
        assertEquals(10f, state.glideXs[0], 0.001f)
        assertEquals(20f, state.glideYs[0], 0.001f)
        assertEquals(10f + 200 * 2f, state.glideXs[state.glidePointCount - 1], 0.001f)
        assertEquals(20f + 200f, state.glideYs[state.glidePointCount - 1], 0.001f)

        state.clearGlidePath()
        assertFalse(state.glideActive)
        assertEquals(0, state.glidePointCount)

        state.startGlidePath(5f, 6f)
        state.clearAll()
        assertFalse(state.glideActive)
        assertEquals(0, state.glidePointCount)
    }

    @Test
    fun keyboardGeometry_exposesCentersAndBuildsNormalizedGlidePath() {
        val layout = LayoutCatalog.resolve(LayoutId.ENGLISH, numberRow = false)
        val geometry = KeyboardGeometry()
        geometry.update(layout, width = 1000, height = 400)

        val qIdx = layout.keys.indexOfFirst { it.output == "q" }
        val pIdx = layout.keys.indexOfFirst { it.output == "p" }
        assertTrue(geometry.centerX(qIdx) < geometry.centerX(pIdx))
        assertEquals(geometry.centerY(qIdx), geometry.centerY(pIdx), 1f)

        val xs = floatArrayOf(geometry.centerX(qIdx), geometry.centerX(pIdx))
        val ys = floatArrayOf(geometry.centerY(qIdx), geometry.centerY(pIdx))
        val path = geometry.buildGlidePath(layout, xs, ys, 2)
        assertNotNull(path)
        assertEquals(LayoutId.ENGLISH, path!!.layoutId)
        assertEquals(2, path.pointCount)
        assertTrue(path.keyWidthNorm in 0.05f..0.2f)
        for (i in 0..25) {
            assertFalse("Missing key center for '${'a' + i}'", path.keyCentersX[i].isNaN())
            assertFalse("Missing key center for '${'a' + i}'", path.keyCentersY[i].isNaN())
        }

        // Fewer than 2 points returns null.
        assertNull(geometry.buildGlidePath(layout, xs, ys, 1))
    }

    @Test
    fun keyboardController_glideHelpersHandleLeadingSpaceAndOneTapBackspaceUndo() {
        // Leading space rules
        assertFalse(KeyboardController.shouldInsertLeadingSpaceBeforeGlide(null))
        assertFalse(KeyboardController.shouldInsertLeadingSpaceBeforeGlide(' '))
        assertFalse(KeyboardController.shouldInsertLeadingSpaceBeforeGlide('\n'))
        assertFalse(KeyboardController.shouldInsertLeadingSpaceBeforeGlide('('))
        assertFalse(KeyboardController.shouldInsertLeadingSpaceBeforeGlide('"'))
        assertTrue(KeyboardController.shouldInsertLeadingSpaceBeforeGlide('o'))
        assertTrue(KeyboardController.shouldInsertLeadingSpaceBeforeGlide('े'))
        assertTrue(KeyboardController.shouldInsertLeadingSpaceBeforeGlide('.'))

        // Sensitive fields never record glide undo
        assertNull(KeyboardController.buildGlideCommitUndo(" world", sensitive = true))

        // Non-sensitive glide commit undo removes both the word and its auto-inserted space in one step
        val undo = KeyboardController.buildGlideCommitUndo(" world", sensitive = false)
        assertNotNull(undo)
        assertEquals(UndoKind.GLIDE_COMMIT, undo!!.kind)

        assertTrue(
            KeyboardController.shouldRevertGlideCommitOnBackspace(
                activeUndo = undo,
                hasRomanInput = false,
                hasSelection = false,
                sensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertGlideCommitOnBackspace(
                activeUndo = undo,
                hasRomanInput = true,
                hasSelection = false,
                sensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertGlideCommitOnBackspace(
                activeUndo = undo,
                hasRomanInput = false,
                hasSelection = true,
                sensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertGlideCommitOnBackspace(
                activeUndo = undo,
                hasRomanInput = false,
                hasSelection = false,
                sensitive = true,
            ),
        )

        val buffer = StringBuilder("hello world")
        val ic = fakeInputConnection(buffer)
        val host = object : ImeHost {
            override val inputConnection: InputConnection get() = ic
            override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text
            override fun performEditorAction() = Unit
            override fun hideInputView() = Unit
            override fun openSettings() = Unit
            override fun applyKeyboardHeightScale(scale: Float) = Unit
            override fun switchToNextInputMethod() = Unit
        }
        val composer = CompositionController(host, uptimeMillis = { 1_000L })
        assertTrue(KeyboardController.revertGlideCommit(composer, ic, undo))
        assertEquals("hello", buffer.toString())
    }

    @Test
    fun settingsSnapshot_enablesGlideTypingAndTrailByDefault() {
        val defaults = SettingsSnapshot()
        assertTrue(defaults.glideTypingEnabled)
        assertTrue(defaults.glideTrailEnabled)
    }

    private fun fakeInputConnection(buffer: StringBuilder): InputConnection {
        return Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "beginBatchEdit", "endBatchEdit", "finishComposingText" -> true
                "getTextBeforeCursor" -> {
                    val n = (args?.getOrNull(0) as? Int) ?: 0
                    val start = (buffer.length - n).coerceAtLeast(0)
                    buffer.substring(start, buffer.length)
                }
                "deleteSurroundingText" -> {
                    val before = (args?.getOrNull(0) as? Int) ?: 0
                    val start = (buffer.length - before).coerceAtLeast(0)
                    buffer.delete(start, buffer.length)
                    true
                }
                "commitText" -> {
                    val text = args?.getOrNull(0)?.toString().orEmpty()
                    buffer.append(text)
                    true
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    else -> null
                }
            }
        } as InputConnection
    }
}
