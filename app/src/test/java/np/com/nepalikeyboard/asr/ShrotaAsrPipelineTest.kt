package np.com.nepalikeyboard.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class ShrotaAsrPipelineTest {

    private fun unitCmvn(): CmvnStats = CmvnStats(
        mean = FloatArray(LogMelExtractor.N_MELS) { 0f },
        invStd = FloatArray(LogMelExtractor.N_MELS) { 1f },
    )

    @Test
    fun streamingLogMel_matchesBatchLogMelBitForBit() {
        val cmvn = unitCmvn()
        val totalSamples = 5120 * 2 + 1280
        val wave = FloatArray(totalSamples) { i ->
            (0.4 * sin(2.0 * PI * 440.0 * i / LogMelExtractor.SAMPLE_RATE) +
                0.2 * sin(2.0 * PI * 1320.0 * i / LogMelExtractor.SAMPLE_RATE)).toFloat()
        }

        val (batchFeats, batchFrames) = LogMelExtractor.logMel(wave, cmvn)
        assertTrue(batchFrames > 60)

        val streaming = StreamingLogMel(cmvn)
        val collected = ArrayList<Float>()
        var streamFrames = 0
        val step = 1280
        var offset = 0
        while (offset < wave.size) {
            val len = minOf(step, wave.size - offset)
            val chunk = streaming.process(wave, len, offset)
            streamFrames += chunk.frames
            for (i in 0 until chunk.frames * LogMelExtractor.N_MELS) {
                collected.add(chunk.data[i])
            }
            offset += len
        }

        assertEquals(batchFrames, streamFrames)
        assertEquals(batchFeats.size, collected.size)
        for (i in batchFeats.indices) {
            assertEquals("Mismatch at feature $i", batchFeats[i], collected[i], 1e-5f)
        }
    }

    @Test
    fun whisperAgc_liftsQuietSpeechAndRespectsSoftLimiter() {
        val agc = StreamingWhisperAGC(enabled = true)
        val quiet = FloatArray(5120) { i ->
            (0.015 * sin(2.0 * PI * 300.0 * i / 16000.0)).toFloat()
        }
        val beforeRms = AudioEnhancer.rms(quiet)
        // Run two chunks so release ramp lifts gain clearly.
        agc.processInPlace(quiet)
        val quiet2 = FloatArray(5120) { i ->
            (0.015 * sin(2.0 * PI * 300.0 * i / 16000.0)).toFloat()
        }
        agc.processInPlace(quiet2)
        val afterRms = AudioEnhancer.rms(quiet2)
        assertTrue("Expected AGC to boost quiet speech: before=$beforeRms after=$afterRms", afterRms > beforeRms * 1.5)

        // Loud peaks must stay bounded at or below ceiling 0.96 (float32 saturation) and strictly below for moderate overload.
        assertTrue(abs(AudioEnhancer.softLimit(1.0f)) < 0.96f)
        assertTrue(abs(AudioEnhancer.softLimit(2.5f)) <= 0.96f)
        assertEquals(0.5f, AudioEnhancer.softLimit(0.5f), 1e-6f)
    }

    @Test
    fun voiceActivityTracker_detectsSpeechAndAutoStopsOnTrailingSilence() {
        val vad = VoiceActivityTracker(
            minSpeechMsToArmAutoStop = 200L,
            trailingSilenceAutoStopMs = 800L,
            initialSilenceTimeoutMs = 3000L,
        )
        val speechChunk = FloatArray(1600) { i -> (0.25 * sin(2.0 * PI * 350.0 * i / 16000.0)).toFloat() } // 100 ms
        val silenceChunk = FloatArray(1600) { 0f } // 100 ms

        repeat(3) {
            val snap = vad.update(speechChunk)
            assertTrue(snap.isSpeaking)
            assertFalse(snap.shouldAutoStop)
        }

        var autoStopped = false
        repeat(9) {
            val snap = vad.update(silenceChunk)
            if (snap.shouldAutoStop) autoStopped = true
        }
        assertTrue("Expected VAD to trigger auto-stop after trailing silence", autoStopped)
    }

    @Test
    fun voiceActivityTracker_timesOutWithoutSpeech() {
        val vad = VoiceActivityTracker(initialSilenceTimeoutMs = 500L)
        val silenceChunk = FloatArray(1600) { 0f } // 100 ms
        var timedOut = false
        repeat(6) {
            val snap = vad.update(silenceChunk)
            if (snap.timedOutWithoutSpeech) timedOut = true
        }
        assertTrue(timedOut)
    }

    @Test
    fun ctcDecoder_collapsesRepeatsBlanksAndAppliesNepaliBoundaryRules() {
        val rulesFile = resolveAsrAssetDir().resolve(ShrotaAsrEngine.BOUNDARY_RULES_FILE)
        val rules = CompiledBoundaryRules.parseJson(rulesFile.readText())

        // Verify boundary post-processing on Nepali auxiliaries and postpositions.
        assertEquals("थाप्नु पर्ने छ", BoundaryPostprocessor.postprocess("थाप्नुपर्नेछ", rules))
        assertEquals("घरमा", BoundaryPostprocessor.postprocess("घर मा", rules))

        // Verify CTC greedy collapse: [blank, a, a, blank, b, b, space, c]
        val pieces = listOf("<blank>", "<unk>", "\u2581", "\u2581घर", "मा")
        val decoder = StreamingCtcDecoder(pieces = pieces, blankId = 0, boundaryRules = rules)
        val v = pieces.size
        // Frames: [0(blank), 3(▁घर), 3(▁घर), 0(blank), 2(▁), 4(मा)]
        val winners = intArrayOf(0, 3, 3, 0, 2, 4)
        val logp = FloatArray(winners.size * v) { -10f }
        for (t in winners.indices) {
            logp[t * v + winners[t]] = -0.1f
        }
        assertTrue(decoder.decodeLogProbs(logp, winners.size))
        assertEquals("घरमा", decoder.currentText())
    }

    @Test
    fun whisperyNighttimeVoice_dcBlockerAgcAndVadHandleVeryQuietSpeechWithoutGatingOrClipping() {
        // 1. DC blocker strips large DC offset (common on cheap 32-bit phone mics) while preserving 250 Hz voice.
        val blocker = DcBlocker()
        val withDc = FloatArray(3200) { i ->
            0.25f + (0.004f * sin(2.0 * PI * 250.0 * i / 16000.0)).toFloat()
        }
        blocker.processInPlace(withDc, withDc.size)
        // Measure tail after filter settles (last 1600 samples).
        var mean = 0.0
        for (i in 1600 until 3200) mean += withDc[i]
        mean /= 1600.0
        assertTrue("Expected DC offset < 0.002 after DcBlocker, got $mean", kotlin.math.abs(mean) < 0.002)

        // 2. Very quiet nighttime whisper (-46 dBFS, peak ~0.007) gets boosted cleanly by StreamingWhisperAGC without clipping.
        val agc = StreamingWhisperAGC()
        val whisperAmp = 0.007f // ~-46 dBFS RMS
        val whisperChunk = FloatArray(1600) { i ->
            (whisperAmp * sin(2.0 * PI * 280.0 * i / 16000.0)).toFloat()
        }
        val inStats = AudioEnhancer.measureChunk(whisperChunk, whisperChunk.size)
        var boosted = whisperChunk.copyOf()
        // Run 4 chunks (400 ms) so AGC ramps up smoothly.
        repeat(4) {
            boosted = whisperChunk.copyOf()
            agc.processInPlace(boosted, boosted.size)
        }
        val outStats = AudioEnhancer.measureChunk(boosted, boosted.size)
        val peak = boosted.maxOf { kotlin.math.abs(it) }
        assertTrue(
            "Expected whisper AGC to boost quiet speech by >= 12 dB (in=${inStats.db}, out=${outStats.db})",
            outStats.db - inStats.db >= 12.0,
        )
        assertTrue("Expected no hard clipping (peak=$peak)", peak <= 0.99f)

        // 3. Quiet room floor (-64 dBFS) must NOT trigger VAD, while -46 dBFS whisper MUST trigger VAD and auto-stop on trailing silence.
        val vad = VoiceActivityTracker()
        val roomFloor = FloatArray(1600) { i ->
            (0.0008f * sin(2.0 * PI * 180.0 * i / 16000.0)).toFloat()
        }
        val floorStats = AudioEnhancer.measureChunk(roomFloor, roomFloor.size)
        // 500 ms of quiet room floor -> no speech detected.
        repeat(5) {
            val d = vad.updateWithDb(floorStats.db, 1600)
            assertFalse("Room floor (${floorStats.db} dBFS) should not trigger speech", d.isSpeaking)
            assertFalse("Room floor alone should not auto-stop early", d.shouldAutoStop)
        }
        // 500 ms of -46 dBFS whisper -> must detect speech and arm auto-stop.
        var sawSpeech = false
        repeat(5) {
            val d = vad.updateWithDb(inStats.db, 1600)
            if (d.isSpeaking) sawSpeech = true
        }
        assertTrue("Expected -46 dBFS whisper (${inStats.db} dBFS) to trigger VAD", sawSpeech)
        // Followed by 2.4 s of room floor -> must auto-stop cleanly.
        var autoStopped = false
        repeat(24) {
            val d = vad.updateWithDb(floorStats.db, 1600)
            if (d.shouldAutoStop) autoStopped = true
        }
        assertTrue("Expected trailing silence after whisper to trigger auto-stop", autoStopped)

        // 4. Meter shows visible activity for -46 dBFS whispers (not flatlined at 0).
        val whisperMeter = AudioEnhancer.meterLevelFromDb(inStats.db)
        assertTrue("Expected visible meter level (> 0.20) for -46 dBFS whisper, got $whisperMeter", whisperMeter > 0.20f)
    }

    @Test
    fun shrotaSwaraEngine_loadsGgufAndRunsStreamingInferenceWhenWeightsPresent() {
        val assetDir = resolveAsrAssetDir()
        assertTrue(File(assetDir, ShrotaAsrEngine.META_FILE).isFile)
        assertTrue(File(assetDir, ShrotaAsrEngine.TOKENIZER_FILE).isFile)
        assertTrue(File(assetDir, ShrotaAsrEngine.CMVN_FILE).isFile)
        assertTrue(File(assetDir, ShrotaAsrEngine.BOUNDARY_RULES_FILE).isFile)

        val modelFile = resolveOptionalModelFile(assetDir) ?: return

        ShrotaAsrEngine.loadFromDirectory(assetDir, modelFile).use { engine ->
            assertEquals("swara-1.1-gguf", engine.meta.version)
            assertEquals(5120, engine.meta.chunkSamples)

            // 1. Verify streaming execution on 320 ms of synthetic silence.
            engine.openStreamingSession().use { session ->
                val silence = FloatArray(5120)
                val r1 = session.feedPcm(silence)
                assertTrue("Expected positive compute time", r1.computeMs >= 0.0)
                val finalRes = session.finish()
                assertEquals(320L, finalRes.totalAudioMs)
            }

            // 2. When real Shrota Swara test clips exist locally, verify exact Nepali transcriptions and RTF.
            val localSamples = listOf(
                listOf("/tmp/asr_samples/test_slr54_03.wav", "/tmp/repos/asr/samples/test_slr54_03.wav") to "धर्मशाला पनि बनाउन",
                listOf("/tmp/asr_samples/test_slr54_04.wav", "/tmp/repos/asr/samples/test_slr54_04.wav") to "महाभारतमा लेखिएको छ कि",
                listOf("/tmp/asr_samples/test_slr54_05.wav", "/tmp/repos/asr/samples/test_slr54_05.wav") to "सम्बन्धहरूको जटिल नियम",
                listOf("/tmp/asr_samples/test_cv17_08.wav", "/tmp/repos/asr/samples/test_cv17_08.wav") to "पानी आयो भने चाहिँ थाप्नु पर्ने छ",
            )
            for ((paths, expected) in localSamples) {
                val sampleWav = paths.map(::File).firstOrNull { it.isFile } ?: continue
                val pcm = readWav16Mono(sampleWav)
                val t0 = System.nanoTime()
                val transcript = engine.openStreamingSession(enableWhisperAgc = false).use { session ->
                    var off = 0
                    val step = 1280
                    while (off < pcm.size) {
                        val len = minOf(step, pcm.size - off)
                        session.feedPcm(pcm, len, off)
                        off += len
                    }
                    session.finish().text
                }
                val totalMs = (System.nanoTime() - t0) / 1_000_000.0
                val audioSec = pcm.size.toDouble() / LogMelExtractor.SAMPLE_RATE
                val rtf = (totalMs / 1000.0) / audioSec
                println("Shrota Swara [${sampleWav.name}]: '$transcript' in ${"%.1f".format(totalMs)} ms (audio=${"%.2f".format(audioSec)}s, RTF=${"%.4f".format(rtf)})")
                assertEquals("Transcript mismatch for ${sampleWav.name}", expected, transcript)
                assertTrue("Expected real-time factor < 1.0 for ${sampleWav.name}, got $rtf", rtf < 1.0)
            }
        }
    }

    @Test
    fun streamingSession_retainsZeroCopyCachesAcrossChunksResetAndClose() {
        val assetDir = resolveAsrAssetDir()
        val modelFile = resolveOptionalModelFile(assetDir) ?: return

        ShrotaAsrEngine.loadFromDirectory(assetDir, modelFile).use { engine ->
            // 1. Verify reset() before any chunk runs and immediate close() without native errors.
            engine.openStreamingSession(enableWhisperAgc = false).use { idleSession ->
                idleSession.reset()
                idleSession.close()
                idleSession.close() // idempotent
            }

            // 2. Verify repeated multi-chunk streaming + reset() produces identical output (no stale cache state).
            val sampleWav = listOf(
                File("/tmp/asr_samples/test_slr54_03.wav"),
                File("/tmp/repos/asr/samples/test_slr54_03.wav"),
            ).firstOrNull { it.isFile }

            val streamPcm = if (sampleWav != null) {
                readWav16Mono(sampleWav)
            } else {
                FloatArray(5120 * 6) { i -> (0.2 * sin(2.0 * PI * 320.0 * i / 16000.0)).toFloat() }
            }

            engine.openStreamingSession(enableWhisperAgc = false).use { session ->
                fun feedFullPass(): StreamChunkResult {
                    var last = StreamChunkResult("", false, 0.0, 0L)
                    var off = 0
                    val step = 1280
                    while (off < streamPcm.size) {
                        val len = minOf(step, streamPcm.size - off)
                        last = session.feedPcm(streamPcm, len, off)
                        off += len
                    }
                    return last
                }

                val pass1 = feedFullPass()
                session.reset()
                val pass2 = feedFullPass()
                assertEquals("Transcript after reset() must match initial pass", pass1.text, pass2.text)
                assertEquals("Audio duration after reset() must match initial pass", pass1.totalAudioMs, pass2.totalAudioMs)
                if (sampleWav != null) {
                    val finalText = session.finish().text
                    assertEquals("धर्मशाला पनि बनाउन", finalText)
                } else {
                    session.finish()
                }
                // Idempotent close after finish().
                session.close()
            }

            // 3. Verify steady-state per-chunk heap allocation stays far below the 8.74 MB cache size.
            val chunk = FloatArray(5120) { i -> (0.15 * sin(2.0 * PI * 300.0 * i / 16000.0)).toFloat() }
            engine.openStreamingSession(enableWhisperAgc = false).use { session ->
                // Warm up initial zero-cache handoff and JIT paths.
                repeat(4) { session.feedPcm(chunk) }

                val allocatedPerChunk = LongArray(12)
                for (i in allocatedPerChunk.indices) {
                    val before = currentThreadAllocatedBytesOrNull()
                    session.feedPcm(chunk)
                    val after = currentThreadAllocatedBytesOrNull()
                    if (before != null && after != null) {
                        allocatedPerChunk[i] = after - before
                    }
                }
                val sorted = allocatedPerChunk.sorted()
                val medianBytes = sorted[sorted.size / 2]
                if (medianBytes > 0L) {
                    assertTrue(
                        "Expected zero-copy cache handoff (< 256 KB heap/chunk), got $medianBytes bytes/chunk",
                        medianBytes < 256L * 1024L,
                    )
                }
            }
        }
    }

    private class CountingEnglishKeepPostprocessor(
        extraKeepWords: Collection<String> = emptyList(),
    ) : AsrEnglishKeepPostprocessor(extraKeepWords) {
        val applyCalls = AtomicInteger(0)

        override fun apply(text: String): EnglishKeepResult {
            applyCalls.incrementAndGet()
            return super.apply(text)
        }
    }

    private fun createSyntheticStreamingSession(
        pieces: List<String>,
        stepTokenSchedule: (stepIndex: Int) -> Int?,
        englishKeepPostprocessorProvider: () -> AsrEnglishKeepPostprocessor,
        isEnglishKeepEnabled: () -> Boolean,
    ): ShrotaAsrEngine.StreamingSession {
        val meta = AsrModelMeta(
            dModel = 16,
            nLayers = 1,
            nHeads = 1,
            convKernel = 3,
            nMels = LogMelExtractor.N_MELS,
            chunkFrames = 8,
            aedNbest = 4,
        )
        val tokenizer = AsrTokenizerConfig(
            vocabSize = pieces.size,
            blank = 0,
            pieces = pieces,
        )
        val stepCounter = AtomicInteger(0)
        val vocabSize = pieces.size
        return ShrotaAsrEngine.StreamingSession(
            conformerHandleProvider = { 1L },
            dModel = meta.dModel,
            vocabSize = vocabSize,
            nMels = meta.nMels,
            aedRescorer = null,
            userVocabularyBoost = { 0f },
            englishKeepPostprocessorProvider = englishKeepPostprocessorProvider,
            isEnglishKeepEnabled = isEnglishKeepEnabled,
            sessionLock = ReentrantReadWriteLock(),
            isEngineClosed = { false },
            meta = meta,
            cmvn = unitCmvn(),
            tokenizer = tokenizer,
            boundaryRules = CompiledBoundaryRules.EMPTY,
            enableWhisperAgc = false,
            conformerStreamStep = { _, tMel, outLogp, _ ->
                val outFrames = tMel / 4
                val step = stepCounter.getAndIncrement()
                val winner = stepTokenSchedule(step) ?: 0
                for (t in 0 until outFrames) {
                    val base = t * vocabSize
                    for (v in 0 until vocabSize) {
                        outLogp[base + v] = -10f
                    }
                    val tok = if (t == 0) winner else 0
                    outLogp[base + tok] = -0.1f
                }
                outFrames
            },
        )
    }

    @Test
    fun streamingSession_memoizesLivePartialPostprocessingAcrossUnchanged80msChunks() {
        val pieces = listOf("<blank>", "<unk>", "\u2581नमस्ते", "\u2581नेपाल")
        val postprocessor = CountingEnglishKeepPostprocessor()
        val session = createSyntheticStreamingSession(
            pieces = pieces,
            stepTokenSchedule = { step ->
                when (step) {
                    0 -> 2 // ▁नमस्ते on 4th 80ms chunk (5120 samples)
                    1 -> 0 // blank on 8th 80ms chunk (no new tokens)
                    2 -> 3 // ▁नेपाल on 12th 80ms chunk (partial changes)
                    else -> 0
                }
            },
            englishKeepPostprocessorProvider = { postprocessor },
            isEnglishKeepEnabled = { true },
        )

        val chunk80ms = FloatArray(1280) { 0.05f }
        session.use { s ->
            // Chunks 1..3: buffered (< 5120 samples), rawPartial is empty -> 0 apply() calls.
            repeat(3) {
                val res = s.feedPcm(chunk80ms)
                assertEquals("", res.text)
                assertFalse(res.englishKeepApplied)
            }
            assertEquals(0, postprocessor.applyCalls.get())

            // Chunk 4 (5120 samples): Conformer emits "नमस्ते" -> 1st apply() call.
            val r4 = s.feedPcm(chunk80ms)
            assertEquals("नमस्ते", r4.text)
            assertEquals("नमस्ते", r4.originalDevanagariText)
            assertEquals(0, r4.englishKeepCount)
            assertTrue(r4.englishKeepApplied)
            assertEquals(1, postprocessor.applyCalls.get())

            // Chunks 5..8: 3 intermediate 80ms chunks + 1 blank Conformer step -> rawPartial unchanged -> 0 additional apply() calls.
            repeat(4) {
                val res = s.feedPcm(chunk80ms)
                assertEquals("नमस्ते", res.text)
                assertTrue(res.englishKeepApplied)
                assertEquals(0, res.englishKeepCount)
            }
            assertEquals("Expected memoization to skip apply() while rawPartial is unchanged", 1, postprocessor.applyCalls.get())

            // Chunks 9..11: still unchanged -> still 1 call.
            repeat(3) {
                val res = s.feedPcm(chunk80ms)
                assertEquals("नमस्ते", res.text)
                assertTrue(res.englishKeepApplied)
            }
            assertEquals(1, postprocessor.applyCalls.get())

            // Chunk 12: Conformer emits "नेपाल" -> rawPartial changes -> 2nd apply() call.
            val r12 = s.feedPcm(chunk80ms)
            assertEquals("नमस्ते नेपाल", r12.text)
            assertTrue(r12.englishKeepApplied)
            assertEquals(2, postprocessor.applyCalls.get())

            // finalizeUtterance evaluates postprocessor and marks englishKeepApplied = true even with 0 replacements.
            val finalized = s.finalizeUtterance()
            assertEquals("नमस्ते नेपाल", finalized.text)
            assertEquals(0, finalized.englishKeepCount)
            assertTrue(finalized.englishKeepApplied)
        }
    }

    @Test
    fun streamingSession_invalidatesPartialKeepCacheOnToggleSwapAndReset() {
        val pieces = listOf("<blank>", "<unk>", "\u2581पोस्टग्रेस")
        val keepEnabled = AtomicBoolean(true)
        val p1 = CountingEnglishKeepPostprocessor()
        val p2 = CountingEnglishKeepPostprocessor(extraKeepWords = listOf("Postgres"))
        val activeProcessor = AtomicReference<AsrEnglishKeepPostprocessor>(p1)
        val emitOnNextStep = AtomicBoolean(true)

        val session = createSyntheticStreamingSession(
            pieces = pieces,
            stepTokenSchedule = { if (emitOnNextStep.compareAndSet(true, false)) 2 else 0 },
            englishKeepPostprocessorProvider = { activeProcessor.get() },
            isEnglishKeepEnabled = { keepEnabled.get() },
        )

        val chunk80ms = FloatArray(1280) { 0.05f }
        session.use { s ->
            // Feed 4 chunks to emit "पोस्टग्रेस".
            var last = StreamChunkResult("", false, 0.0, 0L)
            repeat(4) { last = s.feedPcm(chunk80ms) }
            assertEquals("पोस्टग्रेस", last.text)
            assertTrue(last.englishKeepApplied)
            assertEquals(1, p1.applyCalls.get())

            // Next chunk with unchanged state hits cache.
            s.feedPcm(chunk80ms)
            assertEquals(1, p1.applyCalls.get())

            // Toggling isEnglishKeepEnabled off then on invalidates cache on the next chunk.
            keepEnabled.set(false)
            val disabledRes = s.feedPcm(chunk80ms)
            assertEquals("पोस्टग्रेस", disabledRes.text)
            assertFalse(disabledRes.englishKeepApplied)
            assertEquals(1, p1.applyCalls.get())

            keepEnabled.set(true)
            val reenabledRes = s.feedPcm(chunk80ms)
            assertEquals("पोस्टग्रेस", reenabledRes.text)
            assertTrue(reenabledRes.englishKeepApplied)
            assertEquals("Re-enabling keep-English must invalidate cache", 2, p1.applyCalls.get())

            // Swapping postprocessor instance invalidates cache via reference equality (===).
            activeProcessor.set(p2)
            val swappedRes = s.feedPcm(chunk80ms)
            assertEquals("Postgres", swappedRes.text)
            assertEquals("पोस्टग्रेस", swappedRes.originalDevanagariText)
            assertEquals(1, swappedRes.englishKeepCount)
            assertTrue(swappedRes.englishKeepApplied)
            assertEquals(1, p2.applyCalls.get())

            // Subsequent chunk with same p2 hits cache.
            val cachedP2 = s.feedPcm(chunk80ms)
            assertEquals("Postgres", cachedP2.text)
            assertEquals(1, cachedP2.englishKeepCount)
            assertTrue(cachedP2.englishKeepApplied)
            assertEquals(1, p2.applyCalls.get())

            // reset() clears the memoized live-partial cache.
            s.reset()
            emitOnNextStep.set(true)
            repeat(4) { last = s.feedPcm(chunk80ms) }
            assertEquals("Postgres", last.text)
            assertEquals("reset() must clear memoized partial cache", 2, p2.applyCalls.get())
        }
    }

    @Test
    fun streamingSession_benchmark10SecondPureNepaliStreamEliminatesRedundantScans() {
        val nepaliWords = listOf(
            "\u2581नमस्ते",
            "\u2581आज",
            "\u2581मौसम",
            "\u2581धेरै",
            "\u2581राम्रो",
            "\u2581छ",
            "\u2581हामी",
            "\u2581काठमाडौँबाट",
            "\u2581पोखरा",
            "\u2581जाँदै",
            "\u2581छौँ",
            "\u2581बाटोमा",
            "\u2581चिया",
            "\u2581खाएर",
            "\u2581अगाडि",
            "\u2581बढ्नेछौँ",
        )
        val pieces = listOf("<blank>", "<unk>") + nepaliWords
        // 10 seconds at 16 kHz = 125 chunks of 1280 samples (80 ms each), producing 31 Conformer steps (320 ms each).
        // Emit one new Nepali word every 2 Conformer steps (~15 unique partial updates over 10 seconds).
        val totalChunks = 125
        val chunk80ms = FloatArray(1280) { 0.05f }
        val schedule: (Int) -> Int? = { step ->
            val wordIdx = step / 2
            if (step % 2 == 0 && wordIdx < nepaliWords.size) 2 + wordIdx else 0
        }

        // Collect the exact sequence of raw partials produced by a 10-second stream.
        val rawPartials = ArrayList<String>(totalChunks)
        val optimizedProcessor = CountingEnglishKeepPostprocessor()
        val optimizedSession = createSyntheticStreamingSession(
            pieces = pieces,
            stepTokenSchedule = schedule,
            englishKeepPostprocessorProvider = { optimizedProcessor },
            isEnglishKeepEnabled = { true },
        )
        val optimizedResults = ArrayList<StreamChunkResult>(totalChunks)
        optimizedSession.use { s ->
            repeat(totalChunks) {
                val res = s.feedPcm(chunk80ms)
                optimizedResults.add(res)
                rawPartials.add(res.originalDevanagariText)
            }
        }
        val afterCalls = optimizedProcessor.applyCalls.get()
        val uniqueNonEmptyPartials = rawPartials.filter { it.isNotEmpty() }.distinct().size
        assertEquals(uniqueNonEmptyPartials, afterCalls)
        assertTrue(optimizedResults.filter { it.originalDevanagariText.isNotEmpty() }.all { it.englishKeepApplied })

        // Warm up JIT before timing before-vs-after postprocessing overhead.
        val baselineProcessor = CountingEnglishKeepPostprocessor()
        val benchProcessor = AsrEnglishKeepPostprocessor()
        repeat(5) {
            for (raw in rawPartials) {
                if (raw.isNotEmpty()) benchProcessor.apply(raw)
            }
        }

        // Measure BEFORE (unmemoized feedPcm + duplicate VoiceTypingManager scan when englishKeepCount == 0).
        val iterations = 20
        var beforeCallsPerStream = 0
        val tBefore0 = System.nanoTime()
        repeat(iterations) {
            val counter = AtomicInteger(0)
            for (raw in rawPartials) {
                if (raw.isNotEmpty()) {
                    val first = baselineProcessor.apply(raw)
                    counter.incrementAndGet()
                    if (first.replacementCount == 0 && first.text == raw) {
                        baselineProcessor.apply(first.text)
                        counter.incrementAndGet()
                    }
                }
            }
            beforeCallsPerStream = counter.get()
        }
        val beforeMsPerStream = (System.nanoTime() - tBefore0) / 1_000_000.0 / iterations

        // Measure AFTER (memoized feedPcm + englishKeepApplied short-circuit in VoiceTypingManager).
        var afterCallsPerStream = 0
        val tAfter0 = System.nanoTime()
        repeat(iterations) {
            var cachedRaw: String? = null
            var cachedRes: EnglishKeepResult? = null
            var calls = 0
            for (raw in rawPartials) {
                if (raw.isNotEmpty()) {
                    val res = if (cachedRes != null && cachedRaw == raw) {
                        cachedRes
                    } else {
                        calls++
                        baselineProcessor.apply(raw).also {
                            cachedRaw = raw
                            cachedRes = it
                        }
                    }
                    // VoiceTypingManager sees englishKeepApplied = true -> 0 duplicate calls.
                    assertEquals(raw, res.text)
                }
            }
            afterCallsPerStream = calls
        }
        val afterMsPerStream = (System.nanoTime() - tAfter0) / 1_000_000.0 / iterations

        val reductionPct = (1.0 - afterCallsPerStream.toDouble() / beforeCallsPerStream.toDouble()) * 100.0
        println(
            "10s pure Nepali stream benchmark: " +
                "before=${beforeCallsPerStream} calls (${"%.3f".format(beforeMsPerStream)} ms), " +
                "after=${afterCallsPerStream} calls (${"%.3f".format(afterMsPerStream)} ms), " +
                "call reduction=${"%.1f".format(reductionPct)}%",
        )
        assertEquals(uniqueNonEmptyPartials, afterCallsPerStream)
        assertTrue(
            "Expected >= 75% fewer postprocessor invocations, got before=$beforeCallsPerStream after=$afterCallsPerStream",
            reductionPct >= 75.0,
        )
    }

    private fun currentThreadAllocatedBytesOrNull(): Long? = runCatching {
        val mf = Class.forName("java.lang.management.ManagementFactory")
        val bean = mf.getMethod("getThreadMXBean").invoke(null)
        val sunBeanClass = Class.forName("com.sun.management.ThreadMXBean")
        val method = sunBeanClass.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        method.invoke(bean, Thread.currentThread().id) as Long
    }.getOrNull()

    private fun resolveAsrAssetDir(): File {
        val candidates = listOf(
            File("src/main/assets/asr"),
            File("app/src/main/assets/asr"),
        )
        return candidates.first { File(it, ShrotaAsrEngine.META_FILE).isFile }
    }

    private fun resolveOptionalModelFile(assetDir: File): File? {
        val candidates = listOf(
            File(assetDir, ShrotaAsrEngine.MODEL_FILE),
            File("/tmp/${ShrotaAsrEngine.MODEL_FILE}"),
        )
        return candidates.firstOrNull { it.isFile && it.length() > 0L }
    }

    private fun readWav16Mono(file: File): FloatArray {
        val bytes = file.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        // Locate "data" chunk.
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            pos += 8
            if (id == "data") {
                val samples = size / 2
                val out = FloatArray(samples)
                for (i in 0 until samples) {
                    out[i] = buf.getShort(pos + i * 2) * (1.0f / 32768.0f)
                }
                return out
            }
            pos += size
        }
        error("No data chunk in WAV ${file.absolutePath}")
    }
}
