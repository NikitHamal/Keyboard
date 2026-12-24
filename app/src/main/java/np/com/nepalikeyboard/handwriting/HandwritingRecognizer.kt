package np.com.nepalikeyboard.handwriting

/** Offline Devanagari digital-ink recognizer contract. */
interface HandwritingRecognizer : AutoCloseable {
    /** Recognizes [strokes] and returns up to [maxResults] ranked Devanagari candidates. */
    fun recognize(strokes: List<InkStroke>, maxResults: Int = 5): List<String>
}

/** Lightweight offline recognizer backed by [DevanagariStrokeMatcher] with zero native memory. */
class FallbackHandwritingRecognizer : HandwritingRecognizer {
    override fun recognize(strokes: List<InkStroke>, maxResults: Int): List<String> =
        DevanagariStrokeMatcher.recognize(strokes, maxResults)

    override fun close() = Unit
}
