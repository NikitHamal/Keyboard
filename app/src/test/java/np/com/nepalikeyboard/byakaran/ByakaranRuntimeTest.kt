package np.com.nepalikeyboard.byakaran

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs

class ByakaranRuntimeTest {

    @Test
    fun `f16 roundtrip and q4_b128 q8_0 matvec match dense dot product`() {
        val samples = floatArrayOf(0f, 1f, -1f, 0.5f, -0.25f, 3.5f, -12.75f, 0.0001f)
        for (v in samples) {
            val back = Byk4Quant.f16ToF32(Byk4Quant.f32ToF16(v))
            assertTrue("f16 mismatch for $v: $back", abs(back - v) <= maxOf(1e-3f, abs(v) * 1e-2f))
        }

        val rows = 4
        val cols = 256
        val x = FloatArray(cols) { i -> ((i % 13) - 6) * 0.17f }
        val w = FloatArray(rows * cols) { i -> ((i * 7) % 19 - 9) * 0.09f }

        // FP16 matvec
        val wF16 = Byk4Quant.quantizeFp16(w)
        val outF16 = FloatArray(rows)
        Byk4Quant.matvec(wF16, 0, Byk4DType.FP16, rows, cols, x, 0, outF16, 0)

        // Q8_0 matvec
        val wQ8 = Byk4Quant.quantizeQ8_0(w)
        val outQ8 = FloatArray(rows)
        Byk4Quant.matvec(wQ8, 0, Byk4DType.Q8_0, rows, cols, x, 0, outQ8, 0)

        // Q4_B128 matvec
        val wQ4 = Byk4Quant.quantizeQ4B128(w)
        val outQ4 = FloatArray(rows)
        Byk4Quant.matvec(wQ4, 0, Byk4DType.Q4_B128, rows, cols, x, 0, outQ4, 0)

        for (r in 0 until rows) {
            var expected = 0f
            for (c in 0 until cols) expected += w[r * cols + c] * x[c]
            assertTrue("F16 row $r: ${outF16[r]} vs $expected", abs(outF16[r] - expected) < 0.05f)
            assertTrue("Q8_0 row $r: ${outQ8[r]} vs $expected", abs(outQ8[r] - expected) < 0.15f)
            assertTrue("Q4_B128 row $r: ${outQ4[r]} vs $expected", abs(outQ4[r] - expected) < 1.2f)
        }

        // Embed row check for Q8_0
        val embOut = FloatArray(cols)
        Byk4Quant.embedRow(wQ8, 0, Byk4DType.Q8_0, rowIdx = 2, cols = cols, out = embOut, outOff = 0)
        for (c in 0 until cols) {
            assertTrue(abs(embOut[c] - w[2 * cols + c]) < 0.03f)
        }
    }

    @Test
    fun `rmsnorm rope silu and softmax behave accurately`() {
        val x = floatArrayOf(3f, 4f)
        val w = floatArrayOf(1f, 1f)
        val out = FloatArray(2)
        Byk4Ops.rmsnorm(x, 0, w, out, 0, 2)
        val rms = kotlin.math.sqrt((9f + 16f) / 2f + 1e-6f)
        assertEquals(3f / rms, out[0], 1e-5f)
        assertEquals(4f / rms, out[1], 1e-5f)

        val logits = floatArrayOf(1f, 2f, 3f)
        Byk4Ops.softmaxInplace(logits, 3)
        assertEquals(1f, logits.sum(), 1e-5f)
        assertTrue(logits[2] > logits[1] && logits[1] > logits[0])

        assertEquals(0f, Byk4Ops.silu(0f), 1e-6f)
        assertEquals(0.5f, Byk4Ops.sigmoid(0f), 1e-6f)

        val invFreq = Byk4Ops.ropeInvFreq(4)
        val vec = floatArrayOf(1f, 0f, 1f, 0f)
        Byk4Ops.applyRopeInterleaved(vec, 0, 0, invFreq)
        assertEquals(1f, vec[0], 1e-6f)
        assertEquals(0f, vec[1], 1e-6f)
    }

    @Test
    fun `byk4 format roundtrip and malformed input rejection`() {
        val cfg = ByakaranConfig(
            vocabSize = 16,
            d = 16,
            nEnc = 1,
            nDec = 1,
            nHeads = 2,
            nKvHeads = 2,
            ff = 32,
            maxLen = 32,
            padId = 0,
            bosId = 2,
            eosId = 3,
        )
        val builder = Byk4Builder(
            modelVersion = "v0.1",
            embQuant = EmbQuant.Q8_0,
            config = cfg,
            gatePolicy = GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.35f),
            gatePresets = ByakaranModel.DEFAULT_V0_1_GATE_PRESETS,
        )
        builder.addTensor("t1", listOf(4), Byk4DType.FP16, Byk4Quant.quantizeFp16(floatArrayOf(1f, 2f, 3f, 4f)))
        builder.addTensor("t2", listOf(2, 2), Byk4DType.FP16, Byk4Quant.quantizeFp16(floatArrayOf(0.5f, -0.5f, 1.5f, -1.5f)))
        val raw = builder.finish()

        val parsed = Byk4File.fromBytes(raw)
        assertEquals(16, parsed.header.config.vocabSize)
        assertEquals(2, parsed.header.tensors.size)
        val t1 = parsed.requireTensorMeta("t1")
        assertEquals(0, parsed.tensorBaseOffset(t1) % Byk4File.ALIGNMENT)
        assertEquals(Byk4DType.FP16, t1.dtype)
        val t1Vals = Byk4Quant.dequantFp16(parsed.data, parsed.tensorBaseOffset(t1), 4)
        assertEquals(4f, t1Vals[3], 1e-3f)

        // Bad magic
        val badMagic = raw.copyOf()
        badMagic[0] = 'X'.code.toByte()
        try {
            Byk4File.fromBytes(badMagic)
            fail("Expected bad magic error")
        } catch (expected: Byk4Exception) {
            assertTrue(expected.message!!.lowercase().contains("magic"))
        }

        // Bad version
        val badVer = raw.copyOf()
        badVer[4] = 9
        try {
            Byk4File.fromBytes(badVer)
            fail("Expected unsupported version error")
        } catch (expected: Byk4Exception) {
            assertTrue(expected.message!!.lowercase().contains("version"))
        }

        // Truncated
        try {
            Byk4File.fromBytes(ByteArray(4))
            fail("Expected truncated file error")
        } catch (_: Byk4Exception) {
        }
    }

    @Test
    fun `all five calibrated v0_1 presets and gate modes match spec`() {
        val presets = ByakaranModel.DEFAULT_V0_1_GATE_PRESETS
        assertEquals(5, presets.size)

        val balanced = presets["balanced"]!!
        assertEquals(GateMode.SENT_ONLY, balanced.mode)
        assertEquals(0.35f, balanced.sentThreshold, 1e-6f)

        val highPrec = presets["high_prec_90"]!!
        assertEquals(GateMode.SENT_ONLY, highPrec.mode)
        assertEquals(0.8f, highPrec.sentThreshold, 1e-6f)

        val strict95 = presets["strict_95"]!!
        assertEquals(GateMode.WEIGHTED, strict95.mode)
        assertEquals(0.96f, strict95.sentThreshold, 1e-6f)
        assertEquals(0.5f, strict95.weight!!, 1e-6f)

        val ultra97 = presets["ultra_safe_97"]!!
        assertEquals(GateMode.SENT_ONLY, ultra97.mode)
        assertEquals(0.98f, ultra97.sentThreshold, 1e-6f)

        val max98 = presets["max_safe_98"]!!
        assertEquals(GateMode.WEIGHTED, max98.mode)
        assertEquals(0.99f, max98.sentThreshold, 1e-6f)

        // All 4 gate modes
        assertTrue(GatePolicy(GateMode.SENT_ONLY, 0.5f).shouldDecode(0.6f, 0.1f))
        assertFalse(GatePolicy(GateMode.SENT_ONLY, 0.5f).shouldDecode(0.4f, 0.99f))
        assertTrue(GatePolicy(GateMode.AND_DECODE, 0.5f, maxTokThreshold = 0.8f).shouldDecode(0.6f, 0.85f))
        assertFalse(GatePolicy(GateMode.AND_DECODE, 0.5f, maxTokThreshold = 0.8f).shouldDecode(0.6f, 0.7f))
        assertTrue(GatePolicy(GateMode.OR_DECODE, 0.5f, maxTokThreshold = 0.8f).shouldDecode(0.1f, 0.85f))
        assertFalse(GatePolicy(GateMode.OR_DECODE, 0.5f, maxTokThreshold = 0.8f).shouldDecode(0.1f, 0.5f))
        assertTrue(GatePolicy(GateMode.WEIGHTED, 0.5f, weight = 0.5f).shouldDecode(0.6f, 0.5f))
        assertFalse(GatePolicy(GateMode.WEIGHTED, 0.5f, weight = 0.5f).shouldDecode(0.2f, 0.3f))
    }

    @Test
    fun `synthetic model forward pass copy gate and two-pass refinement execute cleanly`() {
        val modelBytes = buildSyntheticByk4Model()
        val model = ByakaranModel.fromBytes(modelBytes)
        val inputIds = intArrayOf(2, 4, 5, 3)

        val alwaysDecode = GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.0f)
        val pass1 = model.correctIds(
            srcIds = inputIds,
            opts = CorrectionOptions(gateOverride = alwaysDecode, maxPasses = 1, maxNewTokens = 8),
        )
        assertFalse(pass1.earlyExit)
        assertEquals(inputIds.size - 2, pass1.tokErrProbs.size)
        assertTrue(pass1.sentProb in 0f..1f)

        val pass2 = model.correctIds(
            srcIds = inputIds,
            opts = CorrectionOptions(gateOverride = alwaysDecode, maxPasses = 2, maxNewTokens = 8),
        )
        assertFalse(pass2.earlyExit)
        assertTrue(pass2.passes >= 1)
        assertTrue(pass2.outIds.isNotEmpty())
    }

    @Test
    fun `consica v11 bytelevel unigram tokenizer encodes decodes and wraps correctly`() {
        val sampleText = "म घर जान्छु।"
        val utf8Bytes = sampleText.toByteArray(Charsets.UTF_8)
        val vocabEntries = mutableListOf<String>()
        val seen = HashSet<String>()
        fun addPiece(piece: String, score: Double) {
            if (seen.add(piece)) {
                val escaped = piece.replace("\\", "\\\\").replace("\"", "\\\"")
                vocabEntries.add("""["$escaped", $score]""")
            }
        }
        addPiece("<unk>", 0.0)
        val byteChars = buildByteLevelChars()
        for (b in 0..255) {
            addPiece(byteChars[b].toString(), -10.0)
        }
        val gharEncoded = "घर".toByteArray(Charsets.UTF_8).map { byteChars[it.toInt() and 0xFF] }.joinToString("")
        addPiece(gharEncoded, -1.0)

        val json = """
            {
              "pre_tokenizer": { "type": "ByteLevel", "add_prefix_space": false, "use_regex": false },
              "decoder": { "type": "ByteLevel", "add_prefix_space": false, "use_regex": false },
              "added_tokens": [
                { "id": 31744, "content": "<pad>", "special": true },
                { "id": 31745, "content": "<unk>", "special": true },
                { "id": 31746, "content": "<bos>", "special": true },
                { "id": 31747, "content": "<eos>", "special": true }
              ],
              "model": {
                "type": "Unigram",
                "unk_id": 0,
                "vocab": [${vocabEntries.joinToString(",")}]
              }
            }
        """.trimIndent()

        val tok = ByakaranTokenizer.fromJsonString(json)
        val wrapped = tok.encodeWrapped(sampleText, maxInputTokens = 110)
        assertEquals(31746, wrapped.first())
        assertEquals(31747, wrapped.last())
        val decoded = tok.decode(wrapped, skipSpecial = true)
        assertEquals(sampleText, decoded)

        val (decodedSpansText, spans) = tok.decodeWithSpans(wrapped)
        assertEquals(sampleText, decodedSpansText)
        assertEquals(utf8Bytes.size, spans.last().second)

        val contentIds = wrapped.copyOfRange(1, wrapped.size - 1)
        val srcSpans = tok.tokenByteSpansInText(sampleText, contentIds)
        assertEquals(contentIds.size, srcSpans.size)
        assertEquals(0, srcSpans.first().first)
        assertEquals(utf8Bytes.size, srcSpans.last().second)
    }

    @Test
    fun `byakaranGuard normalizes whitespace danda and strict guard fixes`() {
        assertEquals("म घर जान्छु।", ByakaranGuard.byakaranGuard("  म   घर  जान्छु|  "))
        assertEquals("राम्रो छ ।", ByakaranGuard.byakaranGuard("राम्रो छ |"))
        assertEquals("विद्यार्थी परीक्षा आवश्यक।", ByakaranGuard.byakaranGuard("विध्यार्थी परिक्षा आवस्यक।"))
        assertEquals("राजनीति र राष्ट्रिय अध्ययन", ByakaranGuard.byakaranGuard("राजनिती र राष्टिय अध्यन"))
        assertEquals("", ByakaranGuard.byakaranGuard("   "))
    }

    @Test
    fun `verifyWordDiffs preserves protected variants spacing and enforces span gates`() {
        // Regional & Kathmandu variants preserved
        assertEquals(
            "काठमाण्डौ र शहर का मान्छेहरु छन्।",
            ByakaranDiffVerify.verifyWordDiffs(
                srcText = "काठमाण्डौ र शहर का मान्छेहरु छन्।",
                dstText = "काठमाडौं र सहर का मान्छेहरू छन्।",
            ).verifiedText,
        )

        // Space before danda preserved
        assertEquals(
            "नेपाल सुन्दर छ ।",
            ByakaranDiffVerify.verifyWordDiffs(
                srcText = "नेपाल सुन्दर छ ।",
                dstText = "नेपाल सुन्दर छ।",
            ).verifiedText,
        )

        // URL and number preserved
        assertEquals(
            "लिङ्क https://example.com र २०२६ साल",
            ByakaranDiffVerify.verifyWordDiffs(
                srcText = "लिङ्क https://example.com र २०२६ साल",
                dstText = "लिङ्क https://changed.org र २०८० साल",
            ).verifiedText,
        )

        // Legitimate spelling fix accepted when gate passes
        assertEquals(
            "उल्लेख गर्न सकिन्छ।",
            ByakaranDiffVerify.verifyWordDiffs(
                srcText = "उल्लेक गर्न सकिन्छ।",
                dstText = "उल्लेख गर्न सकिन्छ।",
            ).verifiedText,
        )

        // Per-span error probability gate rejects low-confidence edit
        val src = "म घर जान्छु।"
        val pred = "म स्कूल जान्छु।"
        val rejected = ByakaranDiffVerify.verifyWordDiffs(
            srcText = src,
            dstText = pred,
            opts = DiffVerifyOptions(
                minSpanErrProb = 0.75f,
                minEditMargin = 0.15f,
                maxSpanCopyProb = 0.70f,
            ),
            signals = SpanSignals(
                srcTokenSpans = listOf(0 to 4, 4 to 11, 11 to src.toByteArray().size),
                tokErrProbs = floatArrayOf(0.1f, 0.1f, 0.1f),
                dstTokenSpans = listOf(0 to 4, 4 to 20, 20 to pred.toByteArray().size),
                stepPCopy = floatArrayOf(0.95f, 0.95f, 0.95f),
                stepTop1Margin = floatArrayOf(0.05f, 0.05f, 0.05f),
            ),
        )
        assertEquals(src, rejected.verifiedText)
        assertTrue(rejected.revertedCount > 0)
    }

    @Test
    fun `model store manifest parsing sha256 verification and missing model state`() {
        val manifestJson = """
            {
              "version": "v0.1",
              "artifacts": [
                {
                  "filename": "${ByakaranModelStore.MODEL_FILE}",
                  "size_bytes": ${ByakaranModelStore.MODEL_SIZE_BYTES},
                  "sha256": "${ByakaranModelStore.MODEL_SHA256}"
                },
                {
                  "filename": "${ByakaranModelStore.TOKENIZER_FILE}",
                  "size_bytes": ${ByakaranModelStore.TOKENIZER_SIZE_BYTES},
                  "sha256": "${ByakaranModelStore.TOKENIZER_SHA256}"
                }
              ]
            }
        """.trimIndent()
        val manifest = ByakaranModelStore.parseManifest(manifestJson)
        assertEquals("v0.1", manifest.version)
        assertEquals(2, manifest.artifacts.size)
        assertEquals(ByakaranModelStore.MODEL_SHA256, manifest.artifacts[0].sha256)

        val tempDir = Files.createTempDirectory("byakaran-store-test").toFile()
        try {
            assertFalse(ByakaranModelStore.isReadyInDir(tempDir))
            assertEquals(0L, ByakaranModelStore.downloadedSizeBytesInDir(tempDir))

            val sampleFile = File(tempDir, "sample.bin")
            sampleFile.writeBytes("byakaran-v0.1".toByteArray())
            val digest = ByakaranModelStore.sha256Hex(sampleFile)
            assertEquals(64, digest.length)
            assertTrue(ByakaranModelStore.verifySha256(sampleFile, digest))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `byk4 v2 header parsing handles d_model d_ff d_dec_ff and omitted emb_quant and block_size`() {
        val cfg = ByakaranConfig(
            vocabSize = 16,
            d = 16,
            nEnc = 1,
            nDec = 1,
            nHeads = 4,
            nKvHeads = 2,
            ff = 32,
            maxLen = 32,
            padId = 0,
            bosId = 2,
            eosId = 3,
            dDecFf = 24,
        )
        val raw = buildSyntheticByk4V2Model(
            cfg = cfg,
            omitEmbQuant = true,
            omitBlockSize = true,
        )
        val parsed = Byk4File.fromBytes(raw)
        assertEquals(Byk4File.FORMAT_VERSION_V2, parsed.header.formatVersion)
        assertEquals(Byk4File.FORMAT_NAME_V2, parsed.header.format)
        assertEquals("ByakaranSpan", parsed.header.arch)
        assertEquals("v0.1", parsed.header.modelVersion)
        assertEquals(EmbQuant.Q8_0, parsed.header.embQuant)
        assertEquals(16, parsed.header.config.d)
        assertEquals(32, parsed.header.config.ff)
        assertEquals(24, parsed.header.config.dDecFf)
        assertEquals(8, parsed.header.config.kvDim)
        assertEquals(GateMode.SPAN_TAGGER_1PASS, parsed.header.gatePolicy.mode)
        assertEquals(0.7f, parsed.header.gatePolicy.sentThreshold, 1e-6f)
        assertEquals(2.0f, parsed.header.gatePolicy.spanMargin!!, 1e-6f)
        assertEquals(8, parsed.header.gatePolicy.maxSpanTokens)
        assertEquals(1, parsed.header.gatePolicy.passes)

        // Omitted block_size defaults from dtype
        assertEquals(32, parsed.requireTensorMeta("tok_emb.weight").blockSize)
        assertEquals(128, parsed.requireTensorMeta("enc_layers.0.attn.q_proj.weight").blockSize)
        assertEquals(1, parsed.requireTensorMeta("enc_layers.0.attn.k_proj.weight").blockSize)
        assertEquals(Byk4DType.FP16, parsed.requireTensorMeta("enc_layers.0.attn.k_proj.weight").dtype)
        assertEquals(Byk4DType.FP16, parsed.requireTensorMeta("enc_layers.0.attn.v_proj.weight").dtype)

        // Omitted mode in v2 gate_presets inherits span_tagger_1pass
        val ultra = parsed.header.gatePresets["ultra_safe_97"]!!
        assertEquals(GateMode.SPAN_TAGGER_1PASS, ultra.mode)
        assertEquals(0.92f, ultra.sentThreshold, 1e-6f)
        assertEquals(4.0f, ultra.spanMargin!!, 1e-6f)
        assertEquals(8, ultra.maxSpanTokens)
    }

    @Test
    fun `extractSpansFromTags and applySpanEdits handle all 5 tags orphan REPLACE_I and boundary clamp`() {
        val src = intArrayOf(2, 10, 11, 12, 13, 14, 15, 3) // [BOS, 10, 11, 12, 13, 14, 15, EOS]
        // Tags before clamp:
        // idx 0 (BOS): DELETE -> clamped to KEEP (0)
        // idx 1 (10): REPLACE_B (1)
        // idx 2 (11): REPLACE_I (2) -> span (1, 1, 3)
        // idx 3 (12): DELETE (3)
        // idx 4 (13): INSERT_AFTER (4) -> span (4, 4, 5)
        // idx 5 (14): orphan REPLACE_I (2) -> treated as REPLACE_B -> span (1, 5, 6)
        // idx 6 (15): KEEP (0)
        // idx 7 (EOS): REPLACE_B (1) -> clamped to KEEP (0)
        val tags = intArrayOf(3, 1, 2, 3, 4, 2, 0, 1)
        ByakaranModel.clampBoundaryTags(tags, src, padId = 0)
        assertEquals(ByakaranModel.TAG_KEEP, tags[0])
        assertEquals(ByakaranModel.TAG_KEEP, tags[7])

        val spans = ByakaranModel.extractSpansFromTags(tags)
        assertEquals(
            listOf(
                ByakaranModel.SpanEdit(op = ByakaranModel.TAG_REPLACE_B, start = 1, end = 3),
                ByakaranModel.SpanEdit(op = ByakaranModel.TAG_INSERT_AFTER, start = 4, end = 5),
                ByakaranModel.SpanEdit(op = ByakaranModel.TAG_REPLACE_B, start = 5, end = 6),
            ),
            spans,
        )

        val replacements = mapOf(
            (ByakaranModel.TAG_REPLACE_B to 1) to intArrayOf(20, 21),
            (ByakaranModel.TAG_INSERT_AFTER to 4) to intArrayOf(30),
            (ByakaranModel.TAG_REPLACE_B to 5) to IntArray(0), // empty fallback -> keep src[5] = 14
        )
        val edited = ByakaranModel.applySpanEdits(src, tags, replacements, padId = 0)
        assertEquals(listOf(20, 21, 13, 30, 14, 15), edited.toList())

        // Boundary INSERT_AFTER at index 0 (after BOS) is preserved and inserts at start without emitting BOS
        val bosInsertSrc = intArrayOf(2, 10, 3)
        val bosInsertTags = intArrayOf(4, 0, 4)
        ByakaranModel.clampBoundaryTags(bosInsertTags, bosInsertSrc, padId = 0)
        assertEquals(ByakaranModel.TAG_INSERT_AFTER, bosInsertTags[0])
        assertEquals(ByakaranModel.TAG_KEEP, bosInsertTags[2])
        val bosSpans = ByakaranModel.extractSpansFromTags(bosInsertTags)
        assertEquals(listOf(ByakaranModel.SpanEdit(op = ByakaranModel.TAG_INSERT_AFTER, start = 0, end = 1)), bosSpans)
        val bosEdited = ByakaranModel.applySpanEdits(
            bosInsertSrc,
            bosInsertTags,
            mapOf((ByakaranModel.TAG_INSERT_AFTER to 0) to intArrayOf(99)),
            padId = 0,
        )
        assertEquals(listOf(99, 10), bosEdited.toList())
    }

    @Test
    fun `byk4 v2 mixed-dtype encoder sent_err_head early exit margin gate and kv-cached span decoder`() {
        val modelBytes = buildSyntheticByk4V2Model(
            sentBias = 3.0f,
            tagBiases = floatArrayOf(0.0f, 5.0f, -2.0f, -2.0f, -2.0f), // strong REPLACE_B margin (~5.0 > 2.0)
        )
        val model = ByakaranModel.fromBytes(modelBytes)
        assertTrue(model.isSpanV2)
        assertEquals(Byk4File.FORMAT_VERSION_V2, model.formatVersion)

        // Legacy preset names map gracefully on v2 models
        assertEquals(0.85f, model.resolveGatePolicy(CorrectionOptions(preset = "high_prec_90")).sentThreshold, 1e-6f)
        assertEquals(0.85f, model.resolveGatePolicy(CorrectionOptions(preset = "strict_95")).sentThreshold, 1e-6f)
        assertEquals(0.92f, model.resolveGatePolicy(CorrectionOptions(preset = "max_safe_98")).sentThreshold, 1e-6f)

        val inputIds = intArrayOf(2, 4, 5, 3)

        // 1. High sent_threshold triggers early exit before tagging/decoding
        val early = model.correctIds(
            srcIds = inputIds,
            opts = CorrectionOptions(
                gateOverride = GatePolicy(GateMode.SPAN_TAGGER_1PASS, sentThreshold = 0.999f, spanMargin = 2.0f),
            ),
        )
        assertTrue(early.earlyExit)
        assertEquals(1, early.passes)
        assertEquals(listOf(4, 5), early.outIds.toList())

        // 2. High span_margin suppresses all tag edits -> early exit with unchanged content
        val suppressed = model.correctIds(
            srcIds = inputIds,
            opts = CorrectionOptions(
                gateOverride = GatePolicy(GateMode.SPAN_TAGGER_1PASS, sentThreshold = 0.1f, spanMargin = 20.0f),
            ),
        )
        assertTrue(suppressed.earlyExit)
        assertEquals(listOf(4, 5), suppressed.outIds.toList())

        // 3. Passing sent_threshold + span_margin runs Stage B KV-cached span infill decoder
        val decoded = model.correctIds(
            srcIds = inputIds,
            opts = CorrectionOptions(
                gateOverride = GatePolicy(
                    mode = GateMode.SPAN_TAGGER_1PASS,
                    sentThreshold = 0.1f,
                    spanMargin = 1.0f,
                    maxSpanTokens = 4,
                    passes = 1,
                ),
                maxPasses = 2, // v2 always runs 1 pass
            ),
        )
        assertFalse(decoded.earlyExit)
        assertEquals(1, decoded.passes)
        assertTrue(decoded.sentProb > 0.5f)
        assertEquals(2, decoded.tokErrProbs.size)
        assertTrue(decoded.outIds.isNotEmpty())
        // Masked PAD/BOS/EOS must never appear in generated span tokens
        for (id in decoded.outIds) {
            assertTrue("Unexpected special id $id in output", id != 0 && id != 2 && id != 3)
        }
    }

    private fun buildSyntheticByk4V2Model(
        cfg: ByakaranConfig = ByakaranConfig(
            vocabSize = 16,
            d = 16,
            nEnc = 1,
            nDec = 1,
            nHeads = 4,
            nKvHeads = 2,
            ff = 32,
            maxLen = 32,
            padId = 0,
            bosId = 2,
            eosId = 3,
            dDecFf = 24,
        ),
        sentBias: Float = 2.0f,
        tagBiases: FloatArray = floatArrayOf(0.0f, 4.0f, -1.0f, -1.0f, -1.0f),
        omitEmbQuant: Boolean = true,
        omitBlockSize: Boolean = true,
    ): ByteArray {
        val d = cfg.d
        val v = cfg.vocabSize
        val ff = cfg.ff
        val decFf = cfg.dDecFf
        val kvDim = cfg.kvDim

        val b = Byk4Builder(
            modelVersion = "v0.1",
            embQuant = if (omitEmbQuant) null else EmbQuant.Q8_0,
            config = cfg,
            gatePolicy = ByakaranModel.DEFAULT_V2_GATE_PRESETS["balanced"]!!,
            gatePresets = ByakaranModel.DEFAULT_V2_GATE_PRESETS,
            formatVersion = Byk4File.FORMAT_VERSION_V2,
            arch = "ByakaranSpan",
            omitBlockSize = omitBlockSize,
            useV2ConfigKeys = true,
        )
        fun addFp16(name: String, shape: List<Int>, values: FloatArray) {
            b.addTensor(name, shape, Byk4DType.FP16, Byk4Quant.quantizeFp16(values))
        }
        fun addQ4(name: String, shape: List<Int>, values: FloatArray) {
            b.addTensor(name, shape, Byk4DType.Q4_B128, Byk4Quant.quantizeQ4B128(values))
        }

        val onesD = FloatArray(d) { 1f }
        val smallVD = FloatArray(v * d) { i -> ((i % 7) - 3) * 0.05f }
        // Make token 7 have higher positive embedding so greedy decoder picks non-special token cleanly
        for (j in 0 until d) smallVD[7 * d + j] = 0.5f
        val smallDD = FloatArray(d * d) { i -> if (i / d == i % d) 0.1f else 0.01f }
        val smallKvD = FloatArray(kvDim * d) { i -> if (i % d == i / d) 0.1f else 0.01f }
        val small2FFD = FloatArray(2 * ff * d) { 0.01f }
        val smallDF = FloatArray(d * ff) { 0.01f }
        val small2DecFFD = FloatArray(2 * decFf * d) { 0.01f }
        val smallDDecF = FloatArray(d * decFf) { 0.01f }

        b.addTensor("tok_emb.weight", listOf(v, d), Byk4DType.Q8_0, Byk4Quant.quantizeQ8_0(smallVD))

        // Encoder layer 0 (mixed dtypes: q4_b128 for q/o/ffn, fp16 for k_proj/v_proj!)
        addFp16("enc_layers.0.n1.weight", listOf(d), onesD)
        addQ4("enc_layers.0.attn.q_proj.weight", listOf(d, d), smallDD)
        addFp16("enc_layers.0.attn.k_proj.weight", listOf(kvDim, d), smallKvD)
        addFp16("enc_layers.0.attn.v_proj.weight", listOf(kvDim, d), smallKvD)
        addQ4("enc_layers.0.attn.o_proj.weight", listOf(d, d), smallDD)
        addFp16("enc_layers.0.n2.weight", listOf(d), onesD)
        addQ4("enc_layers.0.ffn.w12.weight", listOf(2 * ff, d), small2FFD)
        addQ4("enc_layers.0.ffn.w3.weight", listOf(d, ff), smallDF)
        addFp16("enc_norm.weight", listOf(d), onesD)

        // v2 Tagger & sentence gate heads
        val tagHidden = d / 2
        addFp16("tag_head.0.weight", listOf(tagHidden, d), FloatArray(tagHidden * d) { 0.01f })
        addFp16("tag_head.0.bias", listOf(tagHidden), FloatArray(tagHidden))
        addFp16("tag_head.2.weight", listOf(5, tagHidden), FloatArray(5 * tagHidden) { 0.01f })
        addFp16("tag_head.2.bias", listOf(5), tagBiases)

        addFp16("sent_pool_q.weight", listOf(1, d), FloatArray(d) { 0.1f })
        val sentHidden = d / 2
        addFp16("sent_err_head.0.weight", listOf(sentHidden, 2 * d), FloatArray(sentHidden * 2 * d) { 0.02f })
        addFp16("sent_err_head.0.bias", listOf(sentHidden), FloatArray(sentHidden))
        addFp16("sent_err_head.2.weight", listOf(1, sentHidden), FloatArray(sentHidden) { 0.1f })
        addFp16("sent_err_head.2.bias", listOf(1), floatArrayOf(sentBias))

        // Span conditioning
        addQ4("span_proj.weight", listOf(d, 5 * d), FloatArray(d * 5 * d) { 0.02f })
        addFp16("span_op_emb.weight", listOf(5, d), FloatArray(5 * d) { 0.05f })
        addFp16("span_norm.weight", listOf(d), onesD)

        // Decoder layer 0 (mixed dtypes: fp16 k_proj/v_proj, q4_b128 q/o/ffn with d_dec_ff)
        addFp16("dec_layers.0.n1.weight", listOf(d), onesD)
        addQ4("dec_layers.0.self_attn.q_proj.weight", listOf(d, d), smallDD)
        addFp16("dec_layers.0.self_attn.k_proj.weight", listOf(kvDim, d), smallKvD)
        addFp16("dec_layers.0.self_attn.v_proj.weight", listOf(kvDim, d), smallKvD)
        addQ4("dec_layers.0.self_attn.o_proj.weight", listOf(d, d), smallDD)
        addFp16("dec_layers.0.n2.weight", listOf(d), onesD)
        addQ4("dec_layers.0.cross_attn.q_proj.weight", listOf(d, d), smallDD)
        addFp16("dec_layers.0.cross_attn.k_proj.weight", listOf(kvDim, d), smallKvD)
        addFp16("dec_layers.0.cross_attn.v_proj.weight", listOf(kvDim, d), smallKvD)
        addQ4("dec_layers.0.cross_attn.o_proj.weight", listOf(d, d), smallDD)
        addFp16("dec_layers.0.n3.weight", listOf(d), onesD)
        addQ4("dec_layers.0.ffn.w12.weight", listOf(2 * decFf, d), small2DecFFD)
        addQ4("dec_layers.0.ffn.w3.weight", listOf(d, decFf), smallDDecF)
        addFp16("dec_norm.weight", listOf(d), onesD)

        return b.finish()
    }

    private fun buildSyntheticByk4Model(): ByteArray {
        val d = 16
        val v = 16
        val ff = 32
        val kvDim = 16
        val cfg = ByakaranConfig(
            vocabSize = v,
            d = d,
            nEnc = 1,
            nDec = 1,
            nHeads = 2,
            nKvHeads = 2,
            ff = ff,
            maxLen = 16,
            padId = 0,
            bosId = 2,
            eosId = 3,
        )
        val b = Byk4Builder(
            modelVersion = "v0.1",
            embQuant = EmbQuant.Q8_0,
            config = cfg,
            gatePolicy = GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.35f),
            gatePresets = ByakaranModel.DEFAULT_V0_1_GATE_PRESETS,
        )
        fun addFp16(name: String, shape: List<Int>, values: FloatArray) {
            b.addTensor(name, shape, Byk4DType.FP16, Byk4Quant.quantizeFp16(values))
        }
        fun addQ4(name: String, shape: List<Int>, values: FloatArray) {
            b.addTensor(name, shape, Byk4DType.Q4_B128, Byk4Quant.quantizeQ4B128(values))
        }

        val onesD = FloatArray(d) { 1f }
        val smallVD = FloatArray(v * d) { i -> ((i % 7) - 3) * 0.05f }
        val smallDD = FloatArray(d * d) { i -> if (i / d == i % d) 0.1f else 0.01f }
        val small2FFD = FloatArray(2 * ff * d) { 0.01f }
        val smallDF = FloatArray(d * ff) { 0.01f }

        b.addTensor("tok_emb.weight", listOf(v, d), Byk4DType.Q8_0, Byk4Quant.quantizeQ8_0(smallVD))

        // Encoder layer 0
        addFp16("enc_layers.0.n1.weight", listOf(d), onesD)
        addQ4("enc_layers.0.attn.q_proj.weight", listOf(d, d), smallDD)
        addQ4("enc_layers.0.attn.k_proj.weight", listOf(kvDim, d), smallDD)
        addQ4("enc_layers.0.attn.v_proj.weight", listOf(kvDim, d), smallDD)
        addQ4("enc_layers.0.attn.o_proj.weight", listOf(d, d), smallDD)
        addFp16("enc_layers.0.n2.weight", listOf(d), onesD)
        addQ4("enc_layers.0.ffn.w12.weight", listOf(2 * ff, d), small2FFD)
        addQ4("enc_layers.0.ffn.w3.weight", listOf(d, ff), smallDF)
        addFp16("enc_norm.weight", listOf(d), onesD)

        // Detector heads
        addFp16("tok_err_head.weight", listOf(1, d), FloatArray(d) { 0.05f })
        addFp16("tok_err_head.bias", listOf(1), floatArrayOf(0.5f))
        addFp16("sent_err_head.0.weight", listOf(d / 2, 3 * d), FloatArray((d / 2) * 3 * d) { 0.02f })
        addFp16("sent_err_head.0.bias", listOf(d / 2), FloatArray(d / 2))
        addFp16("sent_err_head.2.weight", listOf(1, d / 2), FloatArray(d / 2) { 0.1f })
        addFp16("sent_err_head.2.bias", listOf(1), floatArrayOf(1.0f))

        // Decoder layer 0
        addFp16("dec_layers.0.n1.weight", listOf(d), onesD)
        addQ4("dec_layers.0.self_attn.q_proj.weight", listOf(d, d), smallDD)
        addQ4("dec_layers.0.self_attn.k_proj.weight", listOf(kvDim, d), smallDD)
        addQ4("dec_layers.0.self_attn.v_proj.weight", listOf(kvDim, d), smallDD)
        addQ4("dec_layers.0.self_attn.o_proj.weight", listOf(d, d), smallDD)
        addFp16("dec_layers.0.n2.weight", listOf(d), onesD)
        addQ4("dec_layers.0.cross_attn.q_proj.weight", listOf(d, d), smallDD)
        addQ4("dec_layers.0.cross_attn.k_proj.weight", listOf(kvDim, d), smallDD)
        addQ4("dec_layers.0.cross_attn.v_proj.weight", listOf(kvDim, d), smallDD)
        addQ4("dec_layers.0.cross_attn.o_proj.weight", listOf(d, d), smallDD)
        addFp16("dec_layers.0.n3.weight", listOf(d), onesD)
        addQ4("dec_layers.0.ffn.w12.weight", listOf(2 * ff, d), small2FFD)
        addQ4("dec_layers.0.ffn.w3.weight", listOf(d, ff), smallDF)
        addFp16("dec_norm.weight", listOf(d), onesD)

        // Copy gate
        addFp16("copy_q.weight", listOf(d, d), smallDD)
        addFp16("copy_k.weight", listOf(d, d), smallDD)
        addFp16("copy_gate.weight", listOf(1, 2 * d), FloatArray(2 * d) { 0.02f })
        addFp16("copy_gate.bias", listOf(1), floatArrayOf(0.0f))

        return b.finish()
    }

    private fun buildByteLevelChars(): CharArray {
        val bs = ArrayList<Int>(256)
        for (b in 33..126) bs.add(b)
        for (b in 161..172) bs.add(b)
        for (b in 174..255) bs.add(b)
        val cs = bs.toMutableList()
        var n = 0
        for (b in 0..255) {
            if (!bs.contains(b)) {
                bs.add(b)
                cs.add(256 + n)
                n++
            }
        }
        val map = CharArray(256)
        for (i in bs.indices) map[bs[i]] = cs[i].toChar()
        return map
    }

    @Test
    fun unambiguousPaaniAndDativeMalaiGuards() {
        assertEquals(
            "आज पानी परेको छ।",
            ByakaranModel.restoreUnambiguousPaani("आज पानी परेको छ।", "आज पनि परेको छ।"),
        )
        assertEquals(
            "पानी पिउनु पर्छ।",
            ByakaranModel.restoreUnambiguousPaani("पानि पिउनु पर्छ।", "पनि पिउनु पर्छ।"),
        )
        assertEquals(
            "मलाई नेपाली भाषा धेरै मन पर्छ।",
            ByakaranModel.restoreUnambiguousNepaliGuards(
                "मलाई नेपाली भाषा धेरै मन पर्छ।",
                "मेरो नेपाली भाषा धेरै मन पर्छ।",
            ),
        )
        assertEquals(
            "मलाई खाना खानु छ।",
            ByakaranModel.restoreUnambiguousNepaliGuards(
                "मलाइ खाना खानु छ।",
                "मैलेलाइ खाना खानु छु।",
            ),
        )
        assertEquals(
            "आज घाम पूर्वबाट उदायो",
            ByakaranModel.restoreUnambiguousNepaliGuards(
                "आज घाम पूर्वबाट उदायो",
                "आज घाम पूर्वबाट उदायौ",
            ),
        )
        assertEquals(
            "तिमी हिजो घर गयौ।",
            ByakaranModel.restoreUnambiguousNepaliGuards(
                "तिमी हिजो घर गयो।",
                "तिमी हिजो घर गयौ।",
            ),
        )
    }
}
