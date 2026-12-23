package np.com.nepalikeyboard

import android.view.inputmethod.InputConnection
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Proxy
import java.util.zip.CRC32
import np.com.nepalikeyboard.ime.CompositionController
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.ImeHost
import np.com.nepalikeyboard.tlm.Keys
import np.com.nepalikeyboard.tlm.TlmPrefixTable
import np.com.nepalikeyboard.tlm.normRoman
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveAuditRegressionTest {

    // -----------------------------------------------------------------------
    // 1. Keys.rkey() exact parity with reference RCL + RSG + finish rules
    // -----------------------------------------------------------------------

    private fun referenceRkey(r: String): String {
        val rcl = listOf(
            "kshy" to "C", "ksh" to "C", "chh" to "C", "ch" to "C",
            "gny" to "J", "gy" to "J", "jny" to "J", "jn" to "J",
            "sh" to "s", "kh" to "K", "gh" to "G", "th" to "T",
            "dh" to "D", "ph" to "P", "bh" to "B", "jh" to "Z",
            "ee" to "i", "ii" to "i", "oo" to "u", "uu" to "u",
            "ks" to "C",
        )
        val rsg = mapOf(
            'x' to 'C', 'f' to 'P', 'w' to 'b', 'v' to 'b',
            'z' to 'j', 'q' to 'k', 'c' to 'C', '6' to 'C',
        )
        val rl = r.lowercase()
        val hasLetter = rl.any { it in 'a'..'z' }
        var s = Regex("([a-z])\\1{2,}").replace(
            rl.filter { it in 'a'..'z' || (hasLetter && it == '6') },
            "$1",
        )
        for ((a, b) in rcl) s = s.replace(a, b)
        s = s.map { rsg[it] ?: it }.joinToString("")
        if (s.isEmpty()) return s
        val sb = StringBuilder(s.length)
        sb.append(s[0])
        for (i in 1 until s.length) {
            val c = s[i]
            if (c == 'a') continue
            if (sb[sb.length - 1] != c) sb.append(c)
        }
        return sb.toString()
    }

    @Test
    fun rkeySinglePassMatchesReferenceAcrossClustersAndEdgeCases() {
        val samples = listOf(
            "",
            "123",
            "6",
            "66",
            "!!!",
            "a",
            "aa",
            "aaa",
            "a6a",
            "6a",
            "namaste",
            "NAMASTE",
            "kshya",
            "kshatriya",
            "ksh",
            "ks",
            "chha",
            "chhaina",
            "chahinchha",
            "xaina",
            "6aina",
            "gnyan",
            "gyan",
            "jnyan",
            "jnana",
            "shrestha",
            "khanda",
            "ghar",
            "thaha",
            "dhanyabad",
            "phool",
            "fool",
            "bhat",
            "jhanda",
            "nepal",
            "nepaal",
            "neepaal",
            "biiro",
            "koora",
            "kuura",
            "vayo",
            "waha",
            "zindagi",
            "quran",
            "chchh",
            "kshkshy",
            "khsh",
            "gnygy",
            "don't",
            "a-b_c.d",
            "chh6x",
            "eeeoooiiiuuu",
            "kshsh",
            "cksh",
            "gnh",
            "jnh",
        )
        for (sample in samples) {
            assertEquals("Mismatch for '$sample'", referenceRkey(sample), Keys.rkey(sample))
        }
    }

    @Test
    fun normRomanAndRkeyCollapseThreePlusLetterRunsPreservingDigraphs() {
        val normCases = listOf(
            "merooo" to "mero",
            "thyooo" to "thyo",
            "parneeeee" to "parne",
            "ayoooo" to "ayo",
            "lathiii" to "lathi",
            "haruuu" to "haru",
            "dhanyabaadddd" to "dhanyabaad",
            "paraaaaa" to "para",
            "hellooo" to "hello",
            "phool" to "phool",
            "geet" to "geet",
            "shree" to "shree",
            "paraa" to "paraa",
            "1000" to "1000",
            "..." to "...",
        )
        for ((inp, want) in normCases) {
            assertEquals("normRoman('$inp')", want, normRoman(inp))
        }

        val rkeyCases = listOf(
            "merooo" to Keys.dkey("मेरो"),
            "thyooo" to Keys.dkey("थ्यो"),
            "parneeeee" to Keys.dkey("पर्ने"),
            "ayoooo" to Keys.dkey("आयो"),
            "lathiii" to Keys.dkey("लाठी"),
            "haruuu" to Keys.dkey("हरू"),
            "dhanyabaadddd" to Keys.dkey("धन्यवाद"),
            "phool" to Keys.dkey("फूल"),
            "geet" to Keys.dkey("गीत"),
            "shree" to Keys.dkey("श्री"),
            "paraa" to Keys.dkey("पारा"),
        )
        for ((inp, want) in rkeyCases) {
            assertEquals("Keys.rkey('$inp')", want, Keys.rkey(inp))
        }
    }

    // -----------------------------------------------------------------------
    // 2. TlmPrefixTable direct byte-cursor decoding (single & sentence rows)
    // -----------------------------------------------------------------------

    @Test
    fun prefixTableDecodesSingleAndSeparateSentenceRankingsAccurately() {
        val fingerprint = 0x123456789ABCDEF0L
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeLong(fingerprint)
        dos.writeInt(2)

        fun writeRow(key: String, separate: Boolean, single: List<Triple<String, Double, String>>, sent: List<Triple<String, Double, String>>?) {
            val rowBytes = ByteArrayOutputStream()
            val rowOut = DataOutputStream(rowBytes)
            rowOut.writeBoolean(separate)
            rowOut.writeByte(single.size)
            for ((w, sc, kind) in single) {
                rowOut.writeUTF(w)
                rowOut.writeDouble(sc)
                rowOut.writeUTF(kind)
            }
            if (separate && sent != null) {
                rowOut.writeByte(sent.size)
                for ((w, sc, kind) in sent) {
                    rowOut.writeUTF(w)
                    rowOut.writeDouble(sc)
                    rowOut.writeUTF(kind)
                }
            }
            val payload = rowBytes.toByteArray()
            dos.writeUTF(key)
            dos.writeShort(payload.size)
            dos.write(payload)
        }

        val sharedSingle = listOf(
            Triple("नमस्ते", -0.125, "direct"),
            Triple("नमस्कार", -1.5, "lex"),
        )
        val sepSingle = listOf(
            Triple("पनि", -0.25, "lex"),
            Triple("पानी", -0.5, "lex"),
        )
        val sepSent = listOf(
            Triple("पानी", -0.1, "lex"),
            Triple("पनि", -0.4, "lex"),
        )

        writeRow("namaste", separate = false, single = sharedSingle, sent = null)
        writeRow("pani", separate = true, single = sepSingle, sent = sepSent)

        val body = baos.toByteArray()
        val crc = CRC32().apply { update(body) }
        dos.writeInt(crc.value.toInt())
        val table = TlmPrefixTable(baos.toByteArray(), fingerprint)

        assertEquals(sharedSingle, table.lookup("namaste", sent = false))
        assertEquals(sharedSingle, table.lookup("namaste", sent = true))
        assertEquals(sepSingle, table.lookup("pani", sent = false))
        assertEquals(sepSent, table.lookup("pani", sent = true))
        assertNull(table.lookup("missing", sent = false))
        assertNull(table.lookup("missing", sent = true))
    }

    // -----------------------------------------------------------------------
    // 3. CompositionController.commitJoined clears active selection state
    // -----------------------------------------------------------------------

    @Test
    fun commitJoinedClearsHasActiveSelectionAndGluesToPreviousWord() {
        val committed = StringBuilder("राम ")
        var composing = ""
        val ic = Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setComposingText" -> {
                    composing = (args?.get(0) as? CharSequence)?.toString().orEmpty()
                    true
                }
                "commitText" -> {
                    composing = ""
                    committed.append((args?.get(0) as? CharSequence)?.toString().orEmpty())
                    true
                }
                "deleteSurroundingText" -> {
                    val before = (args?.get(0) as? Int) ?: 0
                    val count = before.coerceAtMost(committed.length)
                    committed.delete(committed.length - count, committed.length)
                    true
                }
                "getTextBeforeCursor" -> {
                    val req = (args?.get(0) as? Int) ?: 64
                    val full = committed.toString() + composing
                    if (full.length <= req) full else full.substring(full.length - req)
                }
                "getSelectedText" -> null
                "beginBatchEdit", "endBatchEdit" -> true
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as InputConnection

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
        // Simulate stale selection flag before commitJoined.
        composer.noteSelectionUpdate(0, 2)
        assertTrue(composer.hasSelection(ic))

        composer.typeRoman(ic, "ko")
        composer.commitJoined(ic, "को")

        assertEquals("रामको", committed.toString())
        assertFalse(composer.hasSelection(ic))
    }
}
