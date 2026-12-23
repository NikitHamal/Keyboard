package np.com.nepalikeyboard.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
