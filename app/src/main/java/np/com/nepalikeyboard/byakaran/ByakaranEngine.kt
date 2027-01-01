package np.com.nepalikeyboard.byakaran

import android.content.Context
import java.io.File

/**
 * Loaded Byakaran v0.1 runtime pairing a `.byk4` model with its Consica-v11 tokenizer.
 * Thread-safe for concurrent `fix` calls (all mutable inference buffers are per-call).
 */
class ByakaranEngine(
    val model: ByakaranModel,
    val tokenizer: ByakaranTokenizer,
) {
    fun fix(
        text: String,
        preset: String = "balanced",
        maxPasses: Int = 1,
    ): TextCorrectionResult = model.correctText(
        tokenizer = tokenizer,
        text = text,
        opts = CorrectionOptions(
            preset = preset,
            maxPasses = maxPasses,
            applyGuard = true,
            verifyWordDiffs = true,
        ),
    )

    companion object {
        fun loadFromDir(dir: File): ByakaranEngine {
            val modelFile = File(dir, ByakaranModelStore.MODEL_FILE)
            val tokenizerFile = File(dir, ByakaranModelStore.TOKENIZER_FILE)
            require(modelFile.isFile) { "Byakaran v0.1 model file missing: ${modelFile.absolutePath}" }
            require(tokenizerFile.isFile) { "Byakaran v0.1 tokenizer missing: ${tokenizerFile.absolutePath}" }
            val model = ByakaranModel.fromBytes(modelFile.readBytes())
            val tokenizer = ByakaranTokenizer.fromJsonString(tokenizerFile.readText(Charsets.UTF_8))
            return ByakaranEngine(model, tokenizer)
        }

        fun loadFromStore(context: Context): ByakaranEngine =
            loadFromDir(ByakaranModelStore.modelDir(context))
    }
}
