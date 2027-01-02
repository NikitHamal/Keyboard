package np.com.nepalikeyboard.byakaran

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream

class Byk4Exception(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

enum class GateMode(val wireName: String) {
    WEIGHTED("weighted"),
    SENT_ONLY("sent_only"),
    AND_DECODE("and_decode"),
    OR_DECODE("or_decode"),
    SPAN_TAGGER_1PASS("span_tagger_1pass");

    companion object {
        fun fromWireName(name: String): GateMode = when (name) {
            "weighted" -> WEIGHTED
            "sent_only" -> SENT_ONLY
            "and_decode" -> AND_DECODE
            "or_decode" -> OR_DECODE
            "span_tagger_1pass" -> SPAN_TAGGER_1PASS
            else -> throw Byk4Exception("Unsupported gate mode '$name'")
        }
    }
}

data class GatePolicy(
    val mode: GateMode,
    val sentThreshold: Float,
    val maxTokThreshold: Float? = null,
    val weight: Float? = null,
    val spanMargin: Float? = null,
    val maxSpanTokens: Int? = null,
    val passes: Int? = null,
) {
    fun shouldDecode(sentProb: Float, maxTokProb: Float): Boolean = when (mode) {
        GateMode.SENT_ONLY, GateMode.SPAN_TAGGER_1PASS -> sentProb >= sentThreshold
        GateMode.AND_DECODE -> {
            val tokTh = maxTokThreshold ?: 0.0f
            sentProb >= sentThreshold && maxTokProb >= tokTh
        }
        GateMode.OR_DECODE -> {
            val tokTh = maxTokThreshold ?: 1.0f
            sentProb >= sentThreshold || maxTokProb >= tokTh
        }
        GateMode.WEIGHTED -> {
            val w = weight ?: 0.5f
            w * sentProb + (1.0f - w) * maxTokProb >= sentThreshold
        }
    }
}

enum class EmbQuant(val wireName: String, val dtype: Byk4DType) {
    Q8_0("q8_0", Byk4DType.Q8_0),
    Q4_B128("q4_b128", Byk4DType.Q4_B128);

    companion object {
        fun fromWireName(name: String): EmbQuant = when (name) {
            "q8_0" -> Q8_0
            "q4_b128" -> Q4_B128
            else -> throw Byk4Exception("Unsupported emb_quant '$name'")
        }
    }
}

data class ByakaranConfig(
    val vocabSize: Int,
    val d: Int,
    val nEnc: Int,
    val nDec: Int,
    val nHeads: Int,
    val nKvHeads: Int,
    val ff: Int,
    val maxLen: Int,
    val padId: Int,
    val bosId: Int,
    val eosId: Int,
    val dDecFf: Int = ff,
) {
    val headDim: Int get() = d / nHeads
    val kvDim: Int get() = nKvHeads * headDim

    fun validate() {
        if (vocabSize <= 0 || d <= 0 || nHeads <= 0 || nKvHeads <= 0 || ff <= 0 || dDecFf <= 0) {
            throw Byk4Exception("Byakaran config dimensions must be positive")
        }
        if (d % nHeads != 0) {
            throw Byk4Exception("d ($d) must be divisible by n_heads ($nHeads)")
        }
        if (nHeads % nKvHeads != 0) {
            throw Byk4Exception("n_heads ($nHeads) must be divisible by n_kv_heads ($nKvHeads)")
        }
        if (headDim % 2 != 0) {
            throw Byk4Exception("head_dim ($headDim) must be even for RoPE")
        }
    }
}

data class TensorMeta(
    val name: String,
    val shape: IntArray,
    val dtype: Byk4DType,
    val blockSize: Int,
    val offset: Int,
    val nbytes: Int,
)

data class Byk4Header(
    val format: String,
    val formatVersion: Int,
    val arch: String?,
    val modelVersion: String,
    val embQuant: EmbQuant,
    val weightTying: Map<String, String>,
    val config: ByakaranConfig,
    val gatePolicy: GatePolicy,
    val gatePresets: Map<String, GatePolicy>,
    val tensors: List<TensorMeta>,
)

@Serializable
private data class WireByakaranConfig(
    @SerialName("vocab_size") val vocabSize: Int,
    val d: Int? = null,
    @SerialName("d_model") val dModel: Int? = null,
    @SerialName("n_enc") val nEnc: Int,
    @SerialName("n_dec") val nDec: Int,
    @SerialName("n_heads") val nHeads: Int,
    @SerialName("n_kv_heads") val nKvHeads: Int,
    val ff: Int? = null,
    @SerialName("d_ff") val dFf: Int? = null,
    @SerialName("d_dec_ff") val dDecFf: Int? = null,
    @SerialName("max_len") val maxLen: Int,
    @SerialName("pad_id") val padId: Int,
    @SerialName("bos_id") val bosId: Int,
    @SerialName("eos_id") val eosId: Int,
) {
    fun toDomain(): ByakaranConfig {
        val resolvedD = dModel ?: d ?: throw Byk4Exception("Missing config 'd' / 'd_model'")
        val resolvedFf = dFf ?: ff ?: throw Byk4Exception("Missing config 'ff' / 'd_ff'")
        val resolvedDecFf = dDecFf ?: resolvedFf
        return ByakaranConfig(
            vocabSize = vocabSize,
            d = resolvedD,
            nEnc = nEnc,
            nDec = nDec,
            nHeads = nHeads,
            nKvHeads = nKvHeads,
            ff = resolvedFf,
            maxLen = maxLen,
            padId = padId,
            bosId = bosId,
            eosId = eosId,
            dDecFf = resolvedDecFf,
        )
    }
}

@Serializable
private data class WireGatePolicy(
    val mode: String? = null,
    @SerialName("default_preset") val defaultPreset: String? = null,
    @SerialName("sent_threshold") val sentThreshold: Float,
    @SerialName("max_tok_threshold") val maxTokThreshold: Float? = null,
    val weight: Float? = null,
    @SerialName("span_margin") val spanMargin: Float? = null,
    @SerialName("max_span_tokens") val maxSpanTokens: Int? = null,
    val passes: Int? = null,
) {
    fun toDomain(
        defaultMode: GateMode,
        defaultMaxSpanTokens: Int? = null,
        defaultPasses: Int? = null,
    ): GatePolicy = GatePolicy(
        mode = mode?.let { GateMode.fromWireName(it) } ?: defaultMode,
        sentThreshold = sentThreshold,
        maxTokThreshold = maxTokThreshold,
        weight = weight,
        spanMargin = spanMargin,
        maxSpanTokens = maxSpanTokens ?: defaultMaxSpanTokens,
        passes = passes ?: defaultPasses,
    )
}

@Serializable
private data class WireTensorMeta(
    val name: String,
    val shape: List<Int>,
    val dtype: String,
    @SerialName("block_size") val blockSize: Int? = null,
    val offset: Int,
    val nbytes: Int,
)

@Serializable
private data class WireByk4Header(
    val format: String,
    @SerialName("format_version") val formatVersion: Int? = null,
    val arch: String? = null,
    @SerialName("model_version") val modelVersion: String = "v0.1",
    @SerialName("emb_quant") val embQuant: String? = null,
    @SerialName("weight_tying") val weightTying: Map<String, String> = emptyMap(),
    val config: WireByakaranConfig,
    @SerialName("gate_policy") val gatePolicy: WireGatePolicy,
    @SerialName("gate_presets") val gatePresets: Map<String, WireGatePolicy> = emptyMap(),
    val tensors: List<WireTensorMeta>,
)

/**
 * Zero-copy view of a parsed `.byk4` (v1 or v2) binary file backed by a byte array.
 */
class Byk4File private constructor(
    val header: Byk4Header,
    val payloadBaseOffset: Int,
    val data: ByteArray,
    private val index: Map<String, Int>,
) {
    fun tensorMeta(name: String): TensorMeta? = index[name]?.let { header.tensors[it] }

    fun requireTensorMeta(name: String): TensorMeta =
        tensorMeta(name) ?: throw Byk4Exception("Missing required tensor '$name'")

    fun tensorBaseOffset(meta: TensorMeta): Int = payloadBaseOffset + meta.offset

    companion object {
        val MAGIC = byteArrayOf('B'.code.toByte(), 'Y'.code.toByte(), 'K'.code.toByte(), '4'.code.toByte())
        const val FORMAT_VERSION = 1
        const val FORMAT_VERSION_V1 = 1
        const val FORMAT_VERSION_V2 = 2
        const val FORMAT_NAME = "byakaran_q4_b128_v1"
        const val FORMAT_NAME_V1 = "byakaran_q4_b128_v1"
        const val FORMAT_NAME_V2 = "byakaran_span_q4_b128_v2"
        const val ALIGNMENT = 32

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        fun alignUp(value: Int, align: Int = ALIGNMENT): Int =
            ((value + align - 1) / align) * align

        private fun readU32Le(bytes: ByteArray, off: Int): Long {
            return (bytes[off].toLong() and 0xFFL) or
                ((bytes[off + 1].toLong() and 0xFFL) shl 8) or
                ((bytes[off + 2].toLong() and 0xFFL) shl 16) or
                ((bytes[off + 3].toLong() and 0xFFL) shl 24)
        }

        fun fromBytes(bytes: ByteArray): Byk4File {
            if (bytes.size < 12) {
                throw Byk4Exception("byk4 buffer too short: ${bytes.size} bytes (need at least 12)")
            }
            for (i in 0 until 4) {
                if (bytes[i] != MAGIC[i]) {
                    throw Byk4Exception("Invalid byk4 magic (expected BYK4)")
                }
            }
            val version = readU32Le(bytes, 4).toInt()
            if (version != FORMAT_VERSION_V1 && version != FORMAT_VERSION_V2) {
                throw Byk4Exception("Unsupported byk4 format_version: $version (expected $FORMAT_VERSION_V1 or $FORMAT_VERSION_V2)")
            }
            val headerLen = readU32Le(bytes, 8).toInt()
            if (headerLen < 0 || 12L + headerLen.toLong() > bytes.size.toLong()) {
                throw Byk4Exception("byk4 header exceeds file length (headerLen=$headerLen, len=${bytes.size})")
            }
            val headerEnd = 12 + headerLen
            val headerStr = String(bytes, 12, headerLen, Charsets.UTF_8)
            val wire = try {
                json.decodeFromString<WireByk4Header>(headerStr)
            } catch (e: Throwable) {
                throw Byk4Exception("Invalid byk4 header JSON: ${e.message}", e)
            }

            val expectedFormat = if (version == FORMAT_VERSION_V2) FORMAT_NAME_V2 else FORMAT_NAME_V1
            if (wire.format != expectedFormat) {
                throw Byk4Exception("Unsupported byk4 format '${wire.format}' (expected '$expectedFormat')")
            }
            val domainConfig = wire.config.toDomain()
            domainConfig.validate()

            val payloadBaseOffset = alignUp(headerEnd, ALIGNMENT)
            if (bytes.size < payloadBaseOffset) {
                throw Byk4Exception("byk4 buffer too short for aligned payload offset $payloadBaseOffset")
            }

            val tensors = ArrayList<TensorMeta>(wire.tensors.size)
            val index = HashMap<String, Int>(wire.tensors.size * 2)
            for (i in wire.tensors.indices) {
                val wt = wire.tensors[i]
                val end = payloadBaseOffset.toLong() + wt.offset.toLong() + wt.nbytes.toLong()
                if (wt.offset < 0 || wt.nbytes < 0 || end > bytes.size.toLong()) {
                    throw Byk4Exception("Tensor '${wt.name}' exceeds file bounds ($end > ${bytes.size})")
                }
                val dtype = Byk4DType.fromWireName(wt.dtype)
                tensors.add(
                    TensorMeta(
                        name = wt.name,
                        shape = wt.shape.toIntArray(),
                        dtype = dtype,
                        blockSize = wt.blockSize ?: dtype.blockSize,
                        offset = wt.offset,
                        nbytes = wt.nbytes,
                    ),
                )
                index[wt.name] = i
            }

            val defaultMode = if (version == FORMAT_VERSION_V2) GateMode.SPAN_TAGGER_1PASS else GateMode.SENT_ONLY
            val gatePolicy = wire.gatePolicy.toDomain(
                defaultMode = defaultMode,
                defaultMaxSpanTokens = if (version == FORMAT_VERSION_V2) 8 else null,
                defaultPasses = if (version == FORMAT_VERSION_V2) 1 else null,
            )
            val gatePresets = wire.gatePresets.mapValues { (_, preset) ->
                preset.toDomain(
                    defaultMode = gatePolicy.mode,
                    defaultMaxSpanTokens = gatePolicy.maxSpanTokens,
                    defaultPasses = gatePolicy.passes,
                )
            }

            val header = Byk4Header(
                format = wire.format,
                formatVersion = version,
                arch = wire.arch,
                modelVersion = wire.modelVersion,
                embQuant = EmbQuant.fromWireName(wire.embQuant ?: EmbQuant.Q8_0.wireName),
                weightTying = wire.weightTying,
                config = domainConfig,
                gatePolicy = gatePolicy,
                gatePresets = gatePresets,
                tensors = tensors,
            )
            return Byk4File(header, payloadBaseOffset, bytes, index)
        }
    }
}

/** Builder for creating valid `.byk4` (v1 or v2) binary buffers (used in unit tests). */
internal class Byk4Builder(
    private val modelVersion: String,
    private val embQuant: EmbQuant?,
    private val config: ByakaranConfig,
    private val gatePolicy: GatePolicy,
    private val gatePresets: Map<String, GatePolicy>,
    private val formatVersion: Int = Byk4File.FORMAT_VERSION_V1,
    private val arch: String? = null,
    private val omitBlockSize: Boolean = false,
    private val useV2ConfigKeys: Boolean = formatVersion == Byk4File.FORMAT_VERSION_V2,
) {
    private val tensors = ArrayList<WireTensorMeta>()
    private val payload = ByteArrayOutputStream()

    fun addTensor(name: String, shape: List<Int>, dtype: Byk4DType, data: ByteArray) {
        val aligned = Byk4File.alignUp(payload.size(), Byk4File.ALIGNMENT)
        while (payload.size() < aligned) payload.write(0)
        val offset = payload.size()
        payload.write(data)
        tensors.add(
            WireTensorMeta(
                name = name,
                shape = shape,
                dtype = dtype.wireName,
                blockSize = if (omitBlockSize) null else dtype.blockSize,
                offset = offset,
                nbytes = data.size,
            ),
        )
    }

    fun finish(): ByteArray {
        val formatName = if (formatVersion == Byk4File.FORMAT_VERSION_V2) {
            Byk4File.FORMAT_NAME_V2
        } else {
            Byk4File.FORMAT_NAME_V1
        }
        val wireConfig = if (useV2ConfigKeys) {
            WireByakaranConfig(
                vocabSize = config.vocabSize,
                dModel = config.d,
                nEnc = config.nEnc,
                nDec = config.nDec,
                nHeads = config.nHeads,
                nKvHeads = config.nKvHeads,
                dFf = config.ff,
                dDecFf = if (config.dDecFf != config.ff) config.dDecFf else null,
                maxLen = config.maxLen,
                padId = config.padId,
                bosId = config.bosId,
                eosId = config.eosId,
            )
        } else {
            WireByakaranConfig(
                vocabSize = config.vocabSize,
                d = config.d,
                nEnc = config.nEnc,
                nDec = config.nDec,
                nHeads = config.nHeads,
                nKvHeads = config.nKvHeads,
                ff = config.ff,
                maxLen = config.maxLen,
                padId = config.padId,
                bosId = config.bosId,
                eosId = config.eosId,
            )
        }
        val wireHeader = WireByk4Header(
            format = formatName,
            formatVersion = if (formatVersion == Byk4File.FORMAT_VERSION_V2) formatVersion else null,
            arch = arch,
            modelVersion = modelVersion,
            embQuant = embQuant?.wireName,
            weightTying = mapOf("lm_head.weight" to "tok_emb.weight"),
            config = wireConfig,
            gatePolicy = gatePolicy.toWire(omitMode = false),
            gatePresets = gatePresets.mapValues {
                it.value.toWire(omitMode = formatVersion == Byk4File.FORMAT_VERSION_V2)
            },
            tensors = tensors,
        )
        val encoder = Json { encodeDefaults = false }
        val headerJson = encoder.encodeToString(wireHeader).toByteArray(Charsets.UTF_8)
        val headerLen = headerJson.size
        val payloadBase = Byk4File.alignUp(12 + headerLen, Byk4File.ALIGNMENT)
        val payloadBytes = payload.toByteArray()

        val out = ByteArray(payloadBase + payloadBytes.size)
        System.arraycopy(Byk4File.MAGIC, 0, out, 0, 4)
        writeU32Le(out, 4, formatVersion)
        writeU32Le(out, 8, headerLen)
        System.arraycopy(headerJson, 0, out, 12, headerLen)
        System.arraycopy(payloadBytes, 0, out, payloadBase, payloadBytes.size)
        return out
    }

    private fun GatePolicy.toWire(omitMode: Boolean) = WireGatePolicy(
        mode = if (omitMode) null else mode.wireName,
        sentThreshold = sentThreshold,
        maxTokThreshold = maxTokThreshold,
        weight = weight,
        spanMargin = spanMargin,
        maxSpanTokens = maxSpanTokens,
        passes = passes,
    )

    private fun writeU32Le(dst: ByteArray, off: Int, value: Int) {
        dst[off] = (value and 0xFF).toByte()
        dst[off + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
