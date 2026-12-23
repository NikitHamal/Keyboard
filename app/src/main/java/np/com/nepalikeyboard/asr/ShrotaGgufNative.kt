package np.com.nepalikeyboard.asr

/**
 * JNI bridge to the custom C++17/NEON GGUF v3 Shrota Swara runtime (`libshrota_gguf.so`).
 *
 * Replaces ONNX Runtime for both streaming Conformer-CTC (`model.q8_0.gguf`) and
 * optional AED rescoring (`aed.q8_0.gguf`) with 32-byte aligned weight allocations
 * so 32-bit ARM (`armeabi-v7a`) Android Go devices never hit unaligned `SIGBUS` crashes.
 */
internal object ShrotaGgufNative {
    val available: Boolean = try {
        System.loadLibrary("shrota_gguf")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    @JvmStatic external fun nativeLoadConformer(path: String, numThreads: Int): Long
    @JvmStatic external fun nativeFreeConformer(handle: Long)
    @JvmStatic external fun nativeConformerGetDModel(handle: Long): Int
    @JvmStatic external fun nativeConformerGetVocabSize(handle: Long): Int
    @JvmStatic external fun nativeConformerGetNMels(handle: Long): Int
    @JvmStatic external fun nativeConformerGetChunkFrames(handle: Long): Int
    @JvmStatic external fun nativeConformerStreamReset(handle: Long)

    /**
     * Runs one streaming Conformer chunk on [feats] (`[tMel, nMels]` row-major).
     * Writes CTC log-probabilities (`[C, vocabSize]`, where `C = tMel / 4`) into [outLogp]
     * and optionally writes encoder hidden states (`[C, dModel]`) into [outHidden] when non-null.
     * Returns `C` on success or `-1` on error.
     */
    @JvmStatic external fun nativeConformerStreamStep(
        handle: Long,
        feats: FloatArray,
        tMel: Int,
        outLogp: FloatArray,
        outHidden: FloatArray?,
    ): Int

    @JvmStatic external fun nativeLoadAed(path: String, numThreads: Int): Long
    @JvmStatic external fun nativeFreeAed(handle: Long)
    @JvmStatic external fun nativeAedGetBosId(handle: Long): Int
    @JvmStatic external fun nativeAedGetEosId(handle: Long): Int
    @JvmStatic external fun nativeAedGetPadId(handle: Long): Int
    @JvmStatic external fun nativeAedGetMaxLen(handle: Long): Int

    /**
     * Scores [n] candidate hypotheses (`[n, s]` token IDs in [ysIn], valid-token mask in [ysMask])
     * conditioned on [encHidden] (`[tEnc, dModel]` row-major), writing per-hypothesis AED
     * log-probability scores into [outScores]. Returns `0` on success.
     */
    @JvmStatic external fun nativeAedScore(
        handle: Long,
        encHidden: FloatArray,
        tEnc: Int,
        ysIn: IntArray,
        ysMask: FloatArray,
        n: Int,
        s: Int,
        outScores: FloatArray,
    ): Int
}
