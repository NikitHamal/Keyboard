package np.com.nepalikeyboard.byakaran

import java.text.Normalizer

/**
 * Zero-false-positive post-processor (`byakaranGuard`) for Byakaran v0.1.
 *
 * Steps:
 * 1. Unicode NFC normalize, collapse whitespace (`\s+` -> `" "`), and strip leading/trailing whitespace.
 * 2. Replace trailing ASCII `|+` with `।` (preserving any space before `।`).
 * 3. Per whitespace token, strip trailing punctuation from `।,?!;:` and replace the bare word
 *    only if it appears in the 9-word [STRICT_GUARD_FIXES] table.
 */
object ByakaranGuard {
    val STRICT_GUARD_FIXES: Map<String, String> = mapOf(
        "राजनिती" to "राजनीति",
        "राजनितिक" to "राजनीतिक",
        "विध्यार्थी" to "विद्यार्थी",
        "अन्तराष्ट्रिय" to "अन्तर्राष्ट्रिय",
        "प्रतिकृया" to "प्रतिक्रिया",
        "आवस्यक" to "आवश्यक",
        "परिक्षा" to "परीक्षा",
        "अध्यन" to "अध्ययन",
        "राष्टिय" to "राष्ट्रिय",
    )

    private val TRAILING_PUNCT = charArrayOf('।', ',', '?', '!', ';', ':')

    /**
     * Canonical Nepali text normalization (`normalize_ne`):
     * Unicode NFC normalize, collapse whitespace runs (`\s+` -> `" "`), and strip edges.
     */
    fun normalizeNe(text: String): String {
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC)
        val collapsed = StringBuilder(nfc.length)
        var inWs = false
        for (ch in nfc) {
            if (ch.isWhitespace()) {
                if (collapsed.isNotEmpty()) inWs = true
            } else {
                if (inWs) {
                    collapsed.append(' ')
                    inWs = false
                }
                collapsed.append(ch)
            }
        }
        return collapsed.toString()
    }

    fun byakaranGuard(text: String): String {
        val collapsed = normalizeNe(text)
        if (collapsed.isEmpty()) return ""

        val normalized = if (collapsed[collapsed.length - 1] == '|') {
            var end = collapsed.length
            while (end > 0 && collapsed[end - 1] == '|') end--
            collapsed.substring(0, end) + "।"
        } else {
            collapsed
        }

        val tokens = normalized.split(' ')
        val out = StringBuilder(normalized.length)
        for (i in tokens.indices) {
            if (i > 0) out.append(' ')
            val tok = tokens[i]
            val bare = tok.trimEnd(*TRAILING_PUNCT)
            val replacement = STRICT_GUARD_FIXES[bare]
            if (replacement != null) {
                out.append(replacement)
                out.append(tok, bare.length, tok.length)
            } else {
                out.append(tok)
            }
        }
        return out.toString()
    }
}
