package np.com.nepalikeyboard

import android.view.inputmethod.InputConnection
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.StringReader
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.PersonalWord
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.engine.EnglishLexicon
import np.com.nepalikeyboard.ime.CompositionController
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.ImeHost
import np.com.nepalikeyboard.keyboard.isRemovableCandidate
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

    // -----------------------------------------------------------------------
    // 4. Suppressed words are filtered from CandidateEngine while keeping LITERAL chips
    // -----------------------------------------------------------------------

    @Test
    fun candidateEngineFiltersSuppressedWordsAcrossRomanEnglishAndPredictionsKeepingLiteral() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val learning = LearningRepository(storage = null, scope = scope)
            learning.addPersonalWord("नमस्ते", "namaste")
            learning.addPersonalWord("नेपाल", "nepal")
            learning.recordBigram("मेरो", "नमस्ते")
            learning.recordBigram("मेरो", "नेपाल")
            learning.recordBigram("hello", "world")
            learning.recordBigram("hello", "there")
            learning.flush()

            // Suppress one Nepali word and one English word.
            learning.forgetWord("नमस्ते")
            learning.forgetWord("teh")
            learning.forgetWord("the")
            learning.forgetWord("world")
            learning.flush()

            // 1. TLM candidate builder skips suppressed words & overrides, keeps LITERAL.
            val tlmCandidates = CandidateEngine.buildTlmCandidates(
                buffer = "namaste",
                words = listOf("नमस्ते", "नमस्कार"),
                joins = booleanArrayOf(false, false),
                keepLatin = false,
                personalWords = listOf(PersonalWord(word = "नमस्ते", roman = "namaste")),
                preferredOverride = "नमस्ते",
                isSuppressed = learning::isSuppressed,
            )
            assertEquals(CandidateKind.LITERAL, tlmCandidates.first().kind)
            assertEquals("namaste", tlmCandidates.first().text)
            assertFalse(tlmCandidates.any { it.text == "नमस्ते" })
            assertTrue(tlmCandidates.any { it.text == "नमस्कार" })

            // 2. English candidate builder skips suppressed autocorrect targets and completions, keeps LITERAL.
            val englishLexicon = EnglishLexicon.parseTsv(
                BufferedReader(StringReader("the\t50000\nten\t10000\ntea\t9000\nworld\t8000\nthere\t7000\n")),
            )
            val englishResult = CandidateEngine.buildEnglishCandidateResult(
                buffer = "teh",
                previousWord = null,
                lexicon = englishLexicon,
                learning = learning,
                autoCorrectEnabled = true,
            )
            assertEquals(CandidateKind.LITERAL, englishResult.candidates.first().kind)
            assertEquals("teh", englishResult.candidates.first().text)
            assertFalse(englishResult.candidates.any { it.text.equals("the", ignoreCase = true) })
            assertFalse(englishResult.autoCorrection.equals("the", ignoreCase = true))

            // 3. Prediction pipeline skips suppressed learned bigrams while keeping non-suppressed ones.
            val delivered = AtomicReference<List<Candidate>>(emptyList())
            val latch = CountDownLatch(1)
            val engine = CandidateEngine(
                scope = scope,
                learning = learning,
                lexiconProvider = { null },
                englishLexiconProvider = { englishLexicon },
                callback = object : CandidateEngine.Callback {
                    override fun onCandidatesReady(
                        generation: Long,
                        candidates: List<Candidate>,
                        predictionOnly: Boolean,
                        isFinal: Boolean,
                    ) {
                        delivered.set(candidates)
                        latch.countDown()
                    }
                },
                postToMain = { it() },
            )
            engine.submitPrediction(
                generation = 1L,
                previousWord = "मेरो",
                devanagariPrefix = null,
                smartUtilitiesEnabled = false,
                emojiSuggestionsEnabled = false,
            )
            assertTrue("Timed out waiting for predictions", latch.await(3, TimeUnit.SECONDS))
            val predictions = delivered.get()
            assertFalse(predictions.any { it.text == "नमस्ते" })
            assertTrue(predictions.any { it.text == "नेपाल" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun isRemovableCandidateAllowsOnlyRemovableSuggestionKinds() {
        assertTrue(isRemovableCandidate(Candidate(text = "a", kind = CandidateKind.PERSONAL)))
        assertTrue(isRemovableCandidate(Candidate(text = "a", kind = CandidateKind.PREDICTION)))
        assertTrue(isRemovableCandidate(Candidate(text = "a", kind = CandidateKind.LEXICAL)))
        assertTrue(isRemovableCandidate(Candidate(text = "a", kind = CandidateKind.TRANSLITERATION)))

        assertFalse(isRemovableCandidate(Candidate(text = "a", kind = CandidateKind.LITERAL)))
        assertFalse(isRemovableCandidate(Candidate(text = "a", kind = CandidateKind.UTILITY)))
        assertFalse(isRemovableCandidate(Candidate(text = "😀", kind = CandidateKind.EMOJI)))
        assertFalse(isRemovableCandidate(Candidate(text = "क", kind = CandidateKind.HANDWRITING)))
    }
}
