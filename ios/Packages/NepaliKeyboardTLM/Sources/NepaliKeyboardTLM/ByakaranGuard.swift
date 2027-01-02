import Foundation

/// Zero-false-positive post-processor (`byakaranGuard`) for Byakaran v0.1.
public enum ByakaranGuard {
    public static let strictGuardFixes: [String: String] = [
        "राजनिती": "राजनीति",
        "राजनितिक": "राजनीतिक",
        "विध्यार्थी": "विद्यार्थी",
        "अन्तराष्ट्रिय": "अन्तर्राष्ट्रिय",
        "प्रतिकृया": "प्रतिक्रिया",
        "आवस्यक": "आवश्यक",
        "परिक्षा": "परीक्षा",
        "अध्यन": "अध्ययन",
        "राष्टिय": "राष्ट्रिय",
    ]

    private static let trailingPunctScalars: Set<Unicode.Scalar> = Set("।,?!;:".unicodeScalars)

    /// Canonical Nepali text normalization (`normalize_ne`):
    /// Unicode NFC normalize, collapse whitespace runs (`\s+` -> `" "`), and strip edges.
    public static func normalizeNe(_ text: String) -> String {
        let nfc = text.precomposedStringWithCanonicalMapping
        var collapsed = ""
        collapsed.reserveCapacity(nfc.count)
        var inWs = false
        for ch in nfc {
            if ch.isWhitespace {
                if !collapsed.isEmpty {
                    inWs = true
                }
            } else {
                if inWs {
                    collapsed.append(" ")
                    inWs = false
                }
                collapsed.append(ch)
            }
        }
        return collapsed
    }

    public static func byakaranGuard(_ text: String) -> String {
        let collapsed = normalizeNe(text)
        guard !collapsed.isEmpty else { return "" }

        let normalized: String
        if collapsed.hasSuffix("|") {
            var trimmed = collapsed
            while trimmed.hasSuffix("|") {
                trimmed.removeLast()
            }
            normalized = trimmed + "।"
        } else {
            normalized = collapsed
        }

        let tokens = normalized.split(separator: " ", omittingEmptySubsequences: false)
        var outParts: [String] = []
        outParts.reserveCapacity(tokens.count)
        for tokSub in tokens {
            let tok = String(tokSub)
            let (bare, suffix) = splitTrailingPunct(tok)
            if let replacement = strictGuardFixes[bare] {
                outParts.append(replacement + suffix)
            } else {
                outParts.append(tok)
            }
        }
        return outParts.joined(separator: " ")
    }

    private static func splitTrailingPunct(_ token: String) -> (String, String) {
        let scalars = Array(token.unicodeScalars)
        var end = scalars.count
        while end > 0 && trailingPunctScalars.contains(scalars[end - 1]) {
            end -= 1
        }
        let bare = String(String.UnicodeScalarView(scalars[0..<end]))
        let suffix = String(String.UnicodeScalarView(scalars[end..<scalars.count]))
        return (bare, suffix)
    }
}

public enum ByakaranRevertReason: String, Equatable, Sendable {
    case protectedUrl
    case protectedNumber
    case protectedLatin
    case protectedRegionalSpelling
    case protectedProperNoun
    case lowSpanErrProb
    case lowEditMargin
    case highCopyProb
    case preservedPunctuationSpacing
}

public enum ByakaranEditAction: Equatable, Sendable {
    case kept
    case reverted(ByakaranRevertReason)
}

public struct ByakaranWordEdit: Equatable, Sendable {
    public let srcSpan: String
    public let dstSpan: String
    public let srcWordRange: Range<Int>
    public let dstWordRange: Range<Int>
    public let action: ByakaranEditAction

    public init(
        srcSpan: String,
        dstSpan: String,
        srcWordRange: Range<Int>,
        dstWordRange: Range<Int>,
        action: ByakaranEditAction
    ) {
        self.srcSpan = srcSpan
        self.dstSpan = dstSpan
        self.srcWordRange = srcWordRange
        self.dstWordRange = dstWordRange
        self.action = action
    }
}

public struct ByakaranWordDiffReport: Equatable, Sendable {
    public let verifiedText: String
    public let edits: [ByakaranWordEdit]
    public let keptCount: Int
    public let revertedCount: Int

    public static func unchanged(_ text: String) -> ByakaranWordDiffReport {
        ByakaranWordDiffReport(verifiedText: text, edits: [], keptCount: 0, revertedCount: 0)
    }
}

public struct ByakaranDiffVerifyOptions: Equatable, Sendable {
    public var protectedWords: [String]
    public var minSpanErrProb: Float?
    public var minEditMargin: Float?
    public var maxSpanCopyProb: Float?

    public init(
        protectedWords: [String] = [],
        minSpanErrProb: Float? = nil,
        minEditMargin: Float? = nil,
        maxSpanCopyProb: Float? = nil
    ) {
        self.protectedWords = protectedWords
        self.minSpanErrProb = minSpanErrProb
        self.minEditMargin = minEditMargin
        self.maxSpanCopyProb = maxSpanCopyProb
    }
}

public struct ByakaranSpanSignals: Sendable {
    public var srcTokenSpans: [(Int, Int)]
    public var tokErrProbs: [Float]
    public var dstTokenSpans: [(Int, Int)]
    public var stepPCopy: [Float]
    public var stepTop1Margin: [Float]

    public init(
        srcTokenSpans: [(Int, Int)] = [],
        tokErrProbs: [Float] = [],
        dstTokenSpans: [(Int, Int)] = [],
        stepPCopy: [Float] = [],
        stepTop1Margin: [Float] = []
    ) {
        self.srcTokenSpans = srcTokenSpans
        self.tokErrProbs = tokErrProbs
        self.dstTokenSpans = dstTokenSpans
        self.stepPCopy = stepPCopy
        self.stepTop1Margin = stepTop1Margin
    }
}

/// Word-level diff verification, per-word protection rules, and per-span confidence/margin gating
/// for Byakaran v0.1.
public enum ByakaranDiffVerify {
    public static let kathmanduVariants: Set<String> = [
        "काठमाण्डौ",
        "काठमाण्डौं",
        "काठमाण्डू",
        "काठमाडौँ",
        "काठमाडौं",
        "काठमाडौ",
    ]

    private static let trailingPunctScalars: Set<Unicode.Scalar> = Set("।,?!;:".unicodeScalars)
    private static let surroundingPunctScalars: Set<Unicode.Scalar> = Set("।,?!;:()[]{}<>\"'\u{201C}\u{201D}\u{2018}\u{2019}".unicodeScalars)

    private struct WordToken {
        let text: String
        let byteStart: Int
        let byteEnd: Int
        let leadingWs: String
    }

    private enum AlignOp {
        case match(Int, Int)
        case replace(Int, Int)
        case delete(Int)
        case insert(Int)
    }

    private enum Segment {
        case match(Int)
        case edit(srcStart: Int, srcEnd: Int, dstStart: Int, dstEnd: Int)
    }

    public static func verifyWordDiffs(
        srcText: String,
        dstText: String,
        opts: ByakaranDiffVerifyOptions = ByakaranDiffVerifyOptions(),
        signals: ByakaranSpanSignals? = nil
    ) -> ByakaranWordDiffReport {
        if srcText == dstText {
            return .unchanged(srcText)
        }
        let (srcWords, srcTrailingWs) = splitWordsPreservingWs(srcText)
        let (dstWords, _) = splitWordsPreservingWs(dstText)
        if srcWords.isEmpty && dstWords.isEmpty {
            return .unchanged(srcText)
        }

        let ops = alignWords(srcWords, dstWords)
        let segments = buildSegments(ops)

        var out = ""
        out.reserveCapacity(max(srcText.count, dstText.count))
        var edits: [ByakaranWordEdit] = []
        var keptCount = 0
        var revertedCount = 0

        func pushWithWs(_ ws: String, _ text: String) {
            if !out.isEmpty {
                out.append(ws.isEmpty ? " " : ws)
            } else {
                out.append(ws)
            }
            out.append(text)
        }

        for seg in segments {
            switch seg {
            case .match(let si):
                let sw = srcWords[si]
                pushWithWs(sw.leadingWs, sw.text)

            case .edit(let srcStart, let srcEnd, let dstStart, let dstEnd):
                let srcSlice = Array(srcWords[srcStart..<srcEnd])
                let dstSlice = Array(dstWords[dstStart..<dstEnd])
                let srcByteRange: (Int, Int)? = srcStart < srcEnd
                    ? (srcWords[srcStart].byteStart, srcWords[srcEnd - 1].byteEnd)
                    : nil
                let dstByteRange: (Int, Int)? = dstStart < dstEnd
                    ? (dstWords[dstStart].byteStart, dstWords[dstEnd - 1].byteEnd)
                    : nil

                let srcSpan = joinSpan(srcSlice)
                let dstSpan = joinSpan(dstSlice)

                let revertReason = checkSpanProtection(
                    srcWords: srcSlice,
                    dstWords: dstSlice,
                    srcSpan: srcSpan,
                    dstSpan: dstSpan,
                    protectedWords: opts.protectedWords
                ) ?? signals.flatMap {
                    checkSpanConfidence(
                        srcByteRange: srcByteRange,
                        dstByteRange: dstByteRange,
                        opts: opts,
                        signals: $0
                    )
                }

                let action: ByakaranEditAction
                if let reason = revertReason {
                    revertedCount += 1
                    if srcStart < srcEnd {
                        pushWithWs(srcWords[srcStart].leadingWs, srcSpan)
                    }
                    action = .reverted(reason)
                } else {
                    keptCount += 1
                    if dstStart < dstEnd {
                        let ws = srcStart < srcEnd ? srcWords[srcStart].leadingWs : dstWords[dstStart].leadingWs
                        pushWithWs(ws, dstSpan)
                    }
                    action = .kept
                }

                edits.append(
                    ByakaranWordEdit(
                        srcSpan: srcSpan,
                        dstSpan: dstSpan,
                        srcWordRange: srcStart..<srcEnd,
                        dstWordRange: dstStart..<dstEnd,
                        action: action
                    )
                )
            }
        }

        if !out.isEmpty {
            out.append(srcTrailingWs)
        }
        return ByakaranWordDiffReport(
            verifiedText: out,
            edits: edits,
            keptCount: keptCount,
            revertedCount: revertedCount
        )
    }

    private static func joinSpan(_ words: [WordToken]) -> String {
        guard !words.isEmpty else { return "" }
        var s = words[0].text
        for i in 1..<words.count {
            let ws = words[i].leadingWs
            s.append(ws.isEmpty ? " " : ws)
            s.append(words[i].text)
        }
        return s
    }

    private static func splitWordsPreservingWs(_ text: String) -> ([WordToken], String) {
        var words: [WordToken] = []
        var wsStart = text.startIndex
        var wordStart: String.Index? = nil
        var bytePos = 0
        var wordByteStart = 0

        var idx = text.startIndex
        while idx < text.endIndex {
            let ch = text[idx]
            let nextIdx = text.index(after: idx)
            let chBytes = text[idx..<nextIdx].utf8.count
            if ch.isWhitespace {
                if let ws = wordStart {
                    words.append(
                        WordToken(
                            text: String(text[ws..<idx]),
                            byteStart: wordByteStart,
                            byteEnd: bytePos,
                            leadingWs: String(text[wsStart..<ws])
                        )
                    )
                    wordStart = nil
                    wsStart = idx
                }
            } else if wordStart == nil {
                wordStart = idx
                wordByteStart = bytePos
            }
            bytePos += chBytes
            idx = nextIdx
        }

        if let ws = wordStart {
            words.append(
                WordToken(
                    text: String(text[ws..<text.endIndex]),
                    byteStart: wordByteStart,
                    byteEnd: bytePos,
                    leadingWs: String(text[wsStart..<ws])
                )
            )
            return (words, "")
        }
        return (words, String(text[wsStart..<text.endIndex]))
    }

    private static func alignWords(_ src: [WordToken], _ dst: [WordToken]) -> [AlignOp] {
        let m = src.count
        let n = dst.count
        var dp = Array(repeating: Array(repeating: 0, count: n + 1), count: m + 1)
        for i in 0...m { dp[i][0] = i }
        for j in 0...n { dp[0][j] = j }

        if m > 0 && n > 0 {
            for i in 1...m {
                for j in 1...n {
                    let cost = src[i - 1].text == dst[j - 1].text ? 0 : 1
                    dp[i][j] = min(
                        dp[i - 1][j - 1] + cost,
                        min(dp[i - 1][j] + 1, dp[i][j - 1] + 1)
                    )
                }
            }
        }

        var ops: [AlignOp] = []
        var i = m
        var j = n
        while i > 0 || j > 0 {
            if i > 0 && j > 0 && src[i - 1].text == dst[j - 1].text && dp[i][j] == dp[i - 1][j - 1] {
                ops.append(.match(i - 1, j - 1))
                i -= 1
                j -= 1
            } else if i > 0 && j > 0 && dp[i][j] == dp[i - 1][j - 1] + 1 {
                ops.append(.replace(i - 1, j - 1))
                i -= 1
                j -= 1
            } else if i > 0 && dp[i][j] == dp[i - 1][j] + 1 {
                ops.append(.delete(i - 1))
                i -= 1
            } else {
                ops.append(.insert(j - 1))
                j -= 1
            }
        }
        ops.reverse()
        return ops
    }

    private static func buildSegments(_ ops: [AlignOp]) -> [Segment] {
        var segments: [Segment] = []
        var idx = 0
        while idx < ops.count {
            if case .match(let si, _) = ops[idx] {
                segments.append(.match(si))
                idx += 1
                continue
            }
            var srcStart = Int.max
            var srcEnd = 0
            var dstStart = Int.max
            var dstEnd = 0
            var hasSrc = false
            var hasDst = false
            while idx < ops.count {
                switch ops[idx] {
                case .match:
                    break
                case .replace(let si, let di):
                    srcStart = min(srcStart, si); srcEnd = max(srcEnd, si + 1); hasSrc = true
                    dstStart = min(dstStart, di); dstEnd = max(dstEnd, di + 1); hasDst = true
                    idx += 1
                    continue
                case .delete(let si):
                    srcStart = min(srcStart, si); srcEnd = max(srcEnd, si + 1); hasSrc = true
                    idx += 1
                    continue
                case .insert(let di):
                    dstStart = min(dstStart, di); dstEnd = max(dstEnd, di + 1); hasDst = true
                    idx += 1
                    continue
                }
                break
            }
            if !hasSrc { srcStart = 0; srcEnd = 0 }
            if !hasDst { dstStart = 0; dstEnd = 0 }
            segments.append(.edit(srcStart: srcStart, srcEnd: srcEnd, dstStart: dstStart, dstEnd: dstEnd))
        }
        return segments
    }

    private static func stripTrailingPunct(_ s: String) -> String {
        let scalars = Array(s.unicodeScalars)
        var end = scalars.count
        while end > 0 && trailingPunctScalars.contains(scalars[end - 1]) {
            end -= 1
        }
        return String(String.UnicodeScalarView(scalars[0..<end]))
    }

    private static func stripSurroundingPunct(_ s: String) -> String {
        let scalars = Array(s.unicodeScalars)
        var start = 0
        var end = scalars.count
        while start < end && surroundingPunctScalars.contains(scalars[start]) { start += 1 }
        while end > start && surroundingPunctScalars.contains(scalars[end - 1]) { end -= 1 }
        return String(String.UnicodeScalarView(scalars[start..<end]))
    }

    private static func isProtectedUrl(_ tok: String) -> Bool {
        let core = stripSurroundingPunct(tok)
        guard !core.isEmpty else { return false }
        let lower = core.lowercased()
        if lower.hasPrefix("http://") || lower.hasPrefix("https://") || lower.hasPrefix("www.") {
            return true
        }
        if core.hasPrefix("@") || core.hasPrefix("#") {
            return core.count > 1
        }
        if let atIdx = core.firstIndex(of: "@") {
            let after = core[core.index(after: atIdx)...]
            if after.contains(".") { return true }
        }
        return false
    }

    private static func isProtectedNumber(_ tok: String) -> Bool {
        let core = stripSurroundingPunct(tok)
        guard !core.isEmpty else { return false }
        for scalar in core.unicodeScalars {
            let v = scalar.value
            if (v >= 0x30 && v <= 0x39) || (v >= 0x0966 && v <= 0x096F) {
                return true
            }
        }
        return false
    }

    private static func isProtectedLatin(_ tok: String) -> Bool {
        let core = stripSurroundingPunct(tok)
        guard !core.isEmpty else { return false }
        var hasAsciiAlpha = false
        for scalar in core.unicodeScalars {
            let v = scalar.value
            if (v >= 0x41 && v <= 0x5A) || (v >= 0x61 && v <= 0x7A) {
                hasAsciiAlpha = true
            } else if v >= 0x0900 && v <= 0x097F {
                return false
            }
        }
        return hasAsciiAlpha
    }

    private static func isProtectedRegionalSpelling(_ srcTok: String, _ dstTok: String) -> Bool {
        let srcBare = stripTrailingPunct(srcTok).precomposedStringWithCanonicalMapping
        let dstBare = stripTrailingPunct(dstTok).precomposedStringWithCanonicalMapping
        if srcBare == dstBare { return false }

        if (srcBare == "शहर" && dstBare == "सहर") || (srcBare == "सहर" && dstBare == "शहर") {
            return true
        }

        if kathmanduVariants.contains(srcBare) && kathmanduVariants.contains(dstBare) {
            return true
        }
        for sv in kathmanduVariants {
            if srcBare.hasPrefix(sv) && srcBare.count > sv.count {
                let suf = srcBare.dropFirst(sv.count)
                for dv in kathmanduVariants {
                    if dstBare.hasPrefix(dv) && dstBare.dropFirst(dv.count) == suf {
                        return true
                    }
                }
            }
        }

        if (srcBare.hasSuffix("हरु") && dstBare.hasSuffix("हरू") && srcBare.count > 3 && srcBare.dropLast(3) == dstBare.dropLast(3)) ||
            (dstBare.hasSuffix("हरु") && srcBare.hasSuffix("हरू") && dstBare.count > 3 && dstBare.dropLast(3) == srcBare.dropLast(3)) {
            return true
        }
        if (srcBare.contains("हरु") && dstBare.contains("हरू")) || (srcBare.contains("हरू") && dstBare.contains("हरु")) {
            if srcBare.replacingOccurrences(of: "हरु", with: "हरू") == dstBare.replacingOccurrences(of: "हरु", with: "हरू") {
                return true
            }
        }
        return false
    }

    private static func isProtectedProperNoun(_ tok: String, protectedWords: [String]) -> Bool {
        guard !protectedWords.isEmpty else { return false }
        let bareNfc = stripTrailingPunct(tok).precomposedStringWithCanonicalMapping
        let trimmedNfc = stripSurroundingPunct(tok).precomposedStringWithCanonicalMapping
        return protectedWords.contains { w in
            let wb = stripTrailingPunct(w).precomposedStringWithCanonicalMapping
            return !wb.isEmpty && (bareNfc == wb || trimmedNfc == wb)
        }
    }

    private static func isDandaSpacingOnly(_ srcSpan: String, _ dstSpan: String) -> Bool {
        guard srcSpan.contains(" ।") || srcSpan.contains("\t।") else { return false }
        func collapse(_ s: String) -> String {
            let chars = Array(s)
            var out = ""
            out.reserveCapacity(chars.count)
            var i = 0
            while i < chars.count {
                if chars[i].isWhitespace && i + 1 < chars.count && chars[i + 1] == "।" {
                    i += 1
                    continue
                }
                out.append(chars[i])
                i += 1
            }
            return out
        }
        return collapse(srcSpan) == collapse(dstSpan)
    }

    private static func checkSpanProtection(
        srcWords: [WordToken],
        dstWords: [WordToken],
        srcSpan: String,
        dstSpan: String,
        protectedWords: [String]
    ) -> ByakaranRevertReason? {
        if isDandaSpacingOnly(srcSpan, dstSpan) { return .preservedPunctuationSpacing }
        if srcWords.contains(where: { isProtectedUrl($0.text) }) { return .protectedUrl }
        if srcWords.contains(where: { isProtectedNumber($0.text) }) { return .protectedNumber }
        if srcWords.contains(where: { isProtectedLatin($0.text) }) { return .protectedLatin }
        if srcWords.contains(where: { isProtectedProperNoun($0.text, protectedWords: protectedWords) }) {
            return .protectedProperNoun
        }
        if srcWords.count == 1 && dstWords.count == 1 && isProtectedRegionalSpelling(srcWords[0].text, dstWords[0].text) {
            return .protectedRegionalSpelling
        }
        return nil
    }

    private static func checkSpanConfidence(
        srcByteRange: (Int, Int)?,
        dstByteRange: (Int, Int)?,
        opts: ByakaranDiffVerifyOptions,
        signals: ByakaranSpanSignals
    ) -> ByakaranRevertReason? {
        if let minErr = opts.minSpanErrProb, let (sStart, sEnd) = srcByteRange {
            let len = min(signals.srcTokenSpans.count, signals.tokErrProbs.count)
            var maxP: Float = -1.0
            for i in 0..<len {
                let (ts, te) = signals.srcTokenSpans[i]
                if ts < sEnd && te > sStart {
                    if signals.tokErrProbs[i] > maxP { maxP = signals.tokErrProbs[i] }
                }
            }
            if maxP >= 0.0 && maxP < minErr { return .lowSpanErrProb }
        }

        if let minMargin = opts.minEditMargin, let (dStart, dEnd) = dstByteRange {
            let len = min(signals.dstTokenSpans.count, signals.stepTop1Margin.count)
            var sum: Float = 0.0
            var count = 0
            for i in 0..<len {
                let (ts, te) = signals.dstTokenSpans[i]
                if ts < dEnd && te > dStart {
                    sum += signals.stepTop1Margin[i]
                    count += 1
                }
            }
            if count > 0 && (sum / Float(count)) < minMargin { return .lowEditMargin }
        }

        if let maxCopy = opts.maxSpanCopyProb, let (dStart, dEnd) = dstByteRange {
            let len = min(signals.dstTokenSpans.count, signals.stepPCopy.count)
            var sum: Float = 0.0
            var count = 0
            for i in 0..<len {
                let (ts, te) = signals.dstTokenSpans[i]
                if ts < dEnd && te > dStart {
                    sum += signals.stepPCopy[i]
                    count += 1
                }
            }
            if count > 0 && (sum / Float(count)) > maxCopy { return .highCopyProb }
        }

        return nil
    }
}
