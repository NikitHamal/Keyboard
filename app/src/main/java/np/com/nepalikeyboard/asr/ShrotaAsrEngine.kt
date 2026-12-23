package np.com.nepalikeyboard.asr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.max
import kotlin.math.min

@Serializable
data class AsrModelMeta(
    val version: String = "swara-1.1",
    @SerialName("d_model") val dModel: Int = 288,
    @SerialName("n_layers") val nLayers: Int = 14,
    @SerialName("n_heads") val nHeads: Int = 4,
    @SerialName("conv_kernel") val convKernel: Int = 31,
    @SerialName("n_mels") val nMels: Int = 80,
    @SerialName("chunk_frames") val chunkFrames: Int = 8,
    @SerialName("left_chunks") val leftChunks: Int = 32,
    @SerialName("max_cache_len") val maxCacheLen: Int = 256,
) {
    val dHead: Int get() = dModel / nHeads
    val convCacheLen: Int get() = convKernel - 1
    val subSamples: Int get() = 4 * LogMelExtractor.HOP_LENGTH // 640
    val chunkSamples: Int get() = chunkFrames * subSamples // 5120 (320 ms at 16 kHz)
}

@Serializable
private data class CmvnJson(
    val mean: List<Float>,
    val std: List<Float>,
)

data class StreamChunkResult(
    val text: String,
    val emittedNewTokens: Boolean,
    val computeMs: Double,
    val totalAudioMs: Long,
)

/**
 * On-device ONNX Runtime streaming engine for Shrota Swara (`model.stream.int8.onnx`).
 *
 * Uses memory-mapped model loading from `filesDir/asr/<version>/` (downloaded on demand
 * via [AsrModelStore] or extracted once if bundled in assets), XNNPACK when available with
 * automatic CPU fallback, ALL_OPT graph optimization, and strict native tensor lifecycle
 * management so long voice dictations stay flat in RAM.
 */
class ShrotaAsrEngine private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    val meta: AsrModelMeta,
    private val cmvn: CmvnStats,
    private val tokenizer: AsrTokenizerConfig,
    private val boundaryRules: CompiledBoundaryRules,
) : AutoCloseable {

    private val sessionLock = ReentrantReadWriteLock()

    @Volatile
    private var closed = false

    fun openStreamingSession(enableWhisperAgc: Boolean = true): StreamingSession {
        sessionLock.read {
            check(!closed) { "ShrotaAsrEngine has been closed" }
            return StreamingSession(
                env = env,
                session = session,
                sessionLock = sessionLock,
                isEngineClosed = { closed },
                meta = meta,
                cmvn = cmvn,
                tokenizer = tokenizer,
                boundaryRules = boundaryRules,
                enableWhisperAgc = enableWhisperAgc,
            )
        }
    }

    override fun close() {
        sessionLock.write {
            if (closed) return
            closed = true
            runCatching { session.close() }
        }
    }

    /**
     * Stateful 320 ms chunk streaming Conformer-CTC session.
     * Must be used from a single inference thread/dispatcher at a time.
     */
    class StreamingSession internal constructor(
        private val env: OrtEnvironment,
        private val session: OrtSession,
        private val sessionLock: ReentrantReadWriteLock,
        private val isEngineClosed: () -> Boolean,
        private val meta: AsrModelMeta,
        cmvn: CmvnStats,
        tokenizer: AsrTokenizerConfig,
        boundaryRules: CompiledBoundaryRules,
        enableWhisperAgc: Boolean,
    ) : AutoCloseable {

        private val agc = StreamingWhisperAGC(enabled = enableWhisperAgc)
        private val mel = StreamingLogMel(cmvn)
        private val decoder = StreamingCtcDecoder(
            pieces = tokenizer.pieces,
            blankId = tokenizer.blank,
            boundaryRules = boundaryRules,
        )

        private val chunkSamples = meta.chunkSamples // 5120
        private val subSamples = meta.subSamples // 640

        // Reusable PCM ring/staging buffer sized to hold a chunk plus incoming read slices.
        private var pcmPending = FloatArray(chunkSamples * 2)
        private var pcmPendingLen = 0
        private val chunkScratch = FloatArray(chunkSamples)

        // Reusable direct native-order feature buffer and input map for session.run.
        private var featsDirectBuf: FloatBuffer = allocateDirectFloatBuffer(meta.chunkFrames * 4 * meta.nMels)
        private val inputsMap = HashMap<String, OnnxTensor>(8)

        // Native ONNX Runtime state caches carried across chunks.
        // Before the first chunk runs, the six cache tensors are owned directly by this session
        // (retainedResult == null). After each successful chunk, retainedResult owns the six
        // output cache tensors and is released only once the next chunk's outputs are bound.
        private var retainedResult: OrtSession.Result? = null
        private var offsetTensor: OnnxTensor? = null
        private var cacheK: OnnxTensor? = null
        private var cacheV: OnnxTensor? = null
        private var cacheConv: OnnxTensor? = null
        private var cacheSub1: OnnxTensor? = null
        private var cacheSub2: OnnxTensor? = null
        private var totalAudioSamples: Long = 0L
        private var closed: Boolean = false

        init {
            initZeroCaches()
        }

        private fun initZeroCaches() {
            closeCaches()
            val dHead = meta.dHead
            try {
                offsetTensor = OnnxTensor.createTensor(
                    env,
                    allocateDirectLongBuffer(1),
                    longArrayOf(1L),
                )
                cacheK = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(meta.nLayers * 1 * meta.nHeads * meta.maxCacheLen * dHead),
                    longArrayOf(meta.nLayers.toLong(), 1L, meta.nHeads.toLong(), meta.maxCacheLen.toLong(), dHead.toLong()),
                )
                cacheV = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(meta.nLayers * 1 * meta.nHeads * meta.maxCacheLen * dHead),
                    longArrayOf(meta.nLayers.toLong(), 1L, meta.nHeads.toLong(), meta.maxCacheLen.toLong(), dHead.toLong()),
                )
                cacheConv = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(meta.nLayers * 1 * meta.dModel * meta.convCacheLen),
                    longArrayOf(meta.nLayers.toLong(), 1L, meta.dModel.toLong(), meta.convCacheLen.toLong()),
                )
                cacheSub1 = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(1 * meta.nMels * 1),
                    longArrayOf(1L, meta.nMels.toLong(), 1L),
                )
                cacheSub2 = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(1 * meta.dModel * 1),
                    longArrayOf(1L, meta.dModel.toLong(), 1L),
                )
            } catch (t: Throwable) {
                closeCaches()
                throw t
            }
        }

        fun reset() {
            check(!closed) { "StreamingSession is closed" }
            agc.reset()
            mel.reset()
            decoder.reset()
            pcmPendingLen = 0
            totalAudioSamples = 0L
            initZeroCaches()
        }

        /**
         * Appends 16 kHz mono float PCM in [-1, 1], running zero or more 320 ms
         * Conformer-CTC chunks as soon as 5120 samples accumulate.
         */
        fun feedPcm(pcm: FloatArray, length: Int = pcm.size, offset: Int = 0): StreamChunkResult {
            check(!closed) { "StreamingSession is closed" }
            if (length <= 0) {
                return StreamChunkResult(decoder.currentText(), false, 0.0, totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE)
            }

            if (pcmPendingLen + length > pcmPending.size) {
                pcmPending = pcmPending.copyOf(max(pcmPending.size * 2, pcmPendingLen + length))
            }
            pcm.copyInto(pcmPending, destinationOffset = pcmPendingLen, startIndex = offset, endIndex = offset + length)
            pcmPendingLen += length
            totalAudioSamples += length

            var anyEmitted = false
            var totalComputeMs = 0.0
            while (pcmPendingLen >= chunkSamples) {
                pcmPending.copyInto(chunkScratch, destinationOffset = 0, startIndex = 0, endIndex = chunkSamples)
                val remaining = pcmPendingLen - chunkSamples
                if (remaining > 0) {
                    pcmPending.copyInto(pcmPending, destinationOffset = 0, startIndex = chunkSamples, endIndex = pcmPendingLen)
                }
                pcmPendingLen = remaining

                val (emitted, ms) = runChunk(chunkScratch, chunkSamples)
                if (emitted) anyEmitted = true
                totalComputeMs += ms
            }

            return StreamChunkResult(
                text = decoder.currentText(),
                emittedNewTokens = anyEmitted,
                computeMs = totalComputeMs,
                totalAudioMs = totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE,
            )
        }

        /**
         * Zero-pads any residual PCM to the next 640-sample subsampling boundary,
         * runs the final encoder chunk, and returns the final post-processed text.
         */
        fun finish(): StreamChunkResult {
            if (closed) {
                return StreamChunkResult(decoder.currentText(), false, 0.0, totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE)
            }
            var emitted = false
            var computeMs = 0.0
            if (pcmPendingLen > 0) {
                val paddedLen = ((pcmPendingLen + subSamples - 1) / subSamples) * subSamples
                val tailBuf = FloatArray(paddedLen)
                pcmPending.copyInto(tailBuf, destinationOffset = 0, startIndex = 0, endIndex = pcmPendingLen)
                pcmPendingLen = 0
                val (e, ms) = runChunk(tailBuf, paddedLen)
                emitted = e
                computeMs = ms
            }
            val finalResult = StreamChunkResult(
                text = decoder.currentText(),
                emittedNewTokens = emitted,
                computeMs = computeMs,
                totalAudioMs = totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE,
            )
            close()
            return finalResult
        }

        private fun runChunk(pcm: FloatArray, length: Int): Pair<Boolean, Double> {
            agc.processInPlace(pcm, length, 0)
            val melChunk = mel.process(pcm, length, 0)
            val usableFrames = melChunk.frames - (melChunk.frames % 4)
            if (usableFrames < 4) return false to 0.0

            val t0 = System.nanoTime()
            val featFloats = usableFrames * meta.nMels
            if (featsDirectBuf.capacity() < featFloats) {
                featsDirectBuf = allocateDirectFloatBuffer(featFloats)
            }
            featsDirectBuf.clear()
            featsDirectBuf.put(melChunk.data, 0, featFloats)
            featsDirectBuf.flip()

            var emitted = false
            OnnxTensor.createTensor(
                env,
                featsDirectBuf,
                longArrayOf(1L, usableFrames.toLong(), meta.nMels.toLong()),
            ).use { featsTensor ->
                sessionLock.read {
                    check(!isEngineClosed()) { "ShrotaAsrEngine has been closed" }
                    inputsMap["feats"] = featsTensor
                    inputsMap["offset"] = checkNotNull(offsetTensor)
                    inputsMap["cache_k"] = checkNotNull(cacheK)
                    inputsMap["cache_v"] = checkNotNull(cacheV)
                    inputsMap["cache_conv"] = checkNotNull(cacheConv)
                    inputsMap["cache_sub1"] = checkNotNull(cacheSub1)
                    inputsMap["cache_sub2"] = checkNotNull(cacheSub2)

                    val newResults = try {
                        session.run(inputsMap)
                    } finally {
                        inputsMap.clear()
                    }

                    var transferred = false
                    try {
                        val logpTensor = newResults.get("logp").get() as OnnxTensor
                        val shape = logpTensor.info.shape
                        val tFrames = shape[1].toInt()
                        val logpBuf = logpTensor.floatBuffer
                        emitted = decoder.decodeLogProbs(logpBuf, tFrames)

                        // Bind the six native cache output tensors directly from newResults for zero-copy handoff.
                        val nextOffset = newResults.get("new_offset").get() as OnnxTensor
                        val nextK = newResults.get("new_cache_k").get() as OnnxTensor
                        val nextV = newResults.get("new_cache_v").get() as OnnxTensor
                        val nextConv = newResults.get("new_cache_conv").get() as OnnxTensor
                        val nextSub1 = newResults.get("new_cache_sub1").get() as OnnxTensor
                        val nextSub2 = newResults.get("new_cache_sub2").get() as OnnxTensor

                        val prevResult = retainedResult
                        val prevOffset = offsetTensor
                        val prevK = cacheK
                        val prevV = cacheV
                        val prevConv = cacheConv
                        val prevSub1 = cacheSub1
                        val prevSub2 = cacheSub2

                        retainedResult = newResults
                        offsetTensor = nextOffset
                        cacheK = nextK
                        cacheV = nextV
                        cacheConv = nextConv
                        cacheSub1 = nextSub1
                        cacheSub2 = nextSub2
                        transferred = true

                        releaseCaches(prevResult, prevOffset, prevK, prevV, prevConv, prevSub1, prevSub2)
                    } finally {
                        if (!transferred) {
                            runCatching { newResults.close() }
                        }
                    }
                }
            }
            val computeMs = (System.nanoTime() - t0) / 1_000_000.0
            return emitted to computeMs
        }

        private fun allocateDirectFloatBuffer(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()

        private fun allocateDirectLongBuffer(count: Int): LongBuffer =
            ByteBuffer.allocateDirect(count * Long.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asLongBuffer()

        private fun closeCaches() {
            val prevResult = retainedResult
            val prevOffset = offsetTensor
            val prevK = cacheK
            val prevV = cacheV
            val prevConv = cacheConv
            val prevSub1 = cacheSub1
            val prevSub2 = cacheSub2

            retainedResult = null
            offsetTensor = null
            cacheK = null
            cacheV = null
            cacheConv = null
            cacheSub1 = null
            cacheSub2 = null

            releaseCaches(prevResult, prevOffset, prevK, prevV, prevConv, prevSub1, prevSub2)
        }

        private fun releaseCaches(
            result: OrtSession.Result?,
            offset: OnnxTensor?,
            k: OnnxTensor?,
            v: OnnxTensor?,
            conv: OnnxTensor?,
            sub1: OnnxTensor?,
            sub2: OnnxTensor?,
        ) {
            if (result != null) {
                // Output cache tensors belong to OrtSession.Result and are closed together with it.
                runCatching { result.close() }
            } else {
                runCatching { offset?.close() }
                runCatching { k?.close() }
                runCatching { v?.close() }
                runCatching { conv?.close() }
                runCatching { sub1?.close() }
                runCatching { sub2?.close() }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            closeCaches()
        }
    }

    companion object {
        const val ASSET_DIR = "asr"
        const val MODEL_FILE = "model.stream.int8.onnx"
        const val TOKENIZER_FILE = "tokenizer.json"
        const val CMVN_FILE = "cmvn.json"
        const val META_FILE = "meta.json"
        const val BOUNDARY_RULES_FILE = "boundary-rules.v1.json"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Fast check whether the Shrota Swara metadata + weights are ready (downloaded or bundled).
         */
        fun isBundledInAssets(context: Context): Boolean =
            AsrModelStore.hasMetadataAssets(context) && AsrModelStore.isModelReady(context)

        /**
         * Loads Shrota Swara using metadata from Android assets and weights from
         * `filesDir/asr/<version>/model.stream.int8.onnx` (downloaded on demand via [AsrModelStore],
         * or extracted once if bundled in APK assets).
         */
        fun loadFromAssets(context: Context): ShrotaAsrEngine {
            val assets = context.assets
            val metaText = assets.open("$ASSET_DIR/$META_FILE").bufferedReader().use { it.readText() }
            val meta = json.decodeFromString(AsrModelMeta.serializer(), metaText)
            val cmvnText = assets.open("$ASSET_DIR/$CMVN_FILE").bufferedReader().use { it.readText() }
            val cmvnRaw = json.decodeFromString(CmvnJson.serializer(), cmvnText)
            val cmvn = CmvnStats.fromMeanAndStd(cmvnRaw.mean.toFloatArray(), cmvnRaw.std.toFloatArray())
            val tokText = assets.open("$ASSET_DIR/$TOKENIZER_FILE").bufferedReader().use { it.readText() }
            val tokenizer = json.decodeFromString(AsrTokenizerConfig.serializer(), tokText)
            val boundaryRules = runCatching {
                val raw = assets.open("$ASSET_DIR/$BOUNDARY_RULES_FILE").bufferedReader().use { it.readText() }
                CompiledBoundaryRules.parseJson(raw)
            }.getOrDefault(CompiledBoundaryRules.EMPTY)

            val modelFile = ensureExtractedModel(context, meta.version)
            return createEngine(modelFile, meta, cmvn, tokenizer, boundaryRules)
        }

        /**
         * Loads Shrota Swara directly from a filesystem directory (used by JVM unit tests).
         * [modelFile] defaults to `File(dir, MODEL_FILE)` and can be overridden when the ONNX
         * weights are stored outside the APK assets directory.
         */
        fun loadFromDirectory(dir: File, modelFile: File = File(dir, MODEL_FILE)): ShrotaAsrEngine {
            val meta = json.decodeFromString(AsrModelMeta.serializer(), File(dir, META_FILE).readText())
            val cmvnRaw = json.decodeFromString(CmvnJson.serializer(), File(dir, CMVN_FILE).readText())
            val cmvn = CmvnStats.fromMeanAndStd(cmvnRaw.mean.toFloatArray(), cmvnRaw.std.toFloatArray())
            val tokenizer = json.decodeFromString(AsrTokenizerConfig.serializer(), File(dir, TOKENIZER_FILE).readText())
            val boundaryFile = File(dir, BOUNDARY_RULES_FILE)
            val boundaryRules = if (boundaryFile.isFile) {
                CompiledBoundaryRules.parseJson(boundaryFile.readText())
            } else {
                CompiledBoundaryRules.EMPTY
            }
            return createEngine(modelFile, meta, cmvn, tokenizer, boundaryRules)
        }

        private fun ensureExtractedModel(context: Context, version: String): File {
            val targetDir = AsrModelStore.modelDir(context, version)
            val targetFile = AsrModelStore.modelFile(context, version)
            val markerFile = AsrModelStore.readyMarker(context, version)
            if (targetFile.isFile && markerFile.isFile && targetFile.length() > 0L) {
                return targetFile
            }
            check(AsrModelStore.isWeightBundledInAssets(context)) {
                "Shrota Swara model ($version) is not downloaded yet"
            }
            targetDir.mkdirs()
            val tmpFile = File(targetDir, "$MODEL_FILE.tmp")
            context.assets.open("$ASSET_DIR/$MODEL_FILE").use { input ->
                tmpFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            markerFile.writeText(version)
            return targetFile
        }

        private fun createEngine(
            modelFile: File,
            meta: AsrModelMeta,
            cmvn: CmvnStats,
            tokenizer: AsrTokenizerConfig,
            boundaryRules: CompiledBoundaryRules,
        ): ShrotaAsrEngine {
            val env = OrtEnvironment.getEnvironment()
            val cores = Runtime.getRuntime().availableProcessors()
            val intraThreads = min(4, max(2, cores / 2))

            // Prefer XNNPACK on ARM/Android if available, falling back cleanly to optimized CPU.
            val session = runCatching {
                OrtSession.SessionOptions().use { opts ->
                    configureSessionOptions(opts, intraThreads, tryXnnpack = true)
                    env.createSession(modelFile.absolutePath, opts)
                }
            }.getOrElse {
                OrtSession.SessionOptions().use { opts ->
                    configureSessionOptions(opts, intraThreads, tryXnnpack = false)
                    env.createSession(modelFile.absolutePath, opts)
                }
            }
            return ShrotaAsrEngine(env, session, meta, cmvn, tokenizer, boundaryRules)
        }

        private fun configureSessionOptions(
            opts: OrtSession.SessionOptions,
            intraThreads: Int,
            tryXnnpack: Boolean,
        ) {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(intraThreads)
            opts.setInterOpNumThreads(1)
            opts.setMemoryPatternOptimization(true)
            opts.setCPUArenaAllocator(true)
            if (tryXnnpack) {
                runCatching {
                    opts.addXnnpack(mapOf("intra_op_num_threads" to intraThreads.toString()))
                }
            }
        }
    }
}
