import Foundation

public enum ByakaranTokenizerError: Error, CustomStringConvertible {
    case invalidJson(String)

    public var description: String {
        switch self {
        case .invalidJson(let msg): return "ByakaranTokenizerError: \(msg)"
        }
    }
}

/// Pure-Swift Hugging Face `tokenizer.json` runtime for Byakaran v0.1 (Consica-v11 32k
/// ByteLevel `use_regex=false, add_prefix_space=false` + Unigram Viterbi DP, plus BPE/Metaspace).
public final class ByakaranTokenizer: @unchecked Sendable {
    public static let consicaEndOfTextId = 31_744
    public static let consicaPadId = 31_745
    public static let consicaBosId = 31_746
    public static let consicaEosId = 31_747
    public static let defaultMaxInputTokens = 110

    private final class TrieNode {
        var keys: [UInt8] = []
        var children: [Int] = []
        var tokenId: Int = -1
        var score: Double = 0.0
        var hasValue: Bool = false

        func findChild(_ b: UInt8) -> Int {
            let count = keys.count
            if count <= 8 {
                for i in 0..<count {
                    if keys[i] == b { return children[i] }
                    if keys[i] > b { return -1 }
                }
                return -1
            }
            var lo = 0
            var hi = count - 1
            while lo <= hi {
                let mid = (lo + hi) >> 1
                let k = keys[mid]
                if k == b { return children[mid] }
                if k < b { lo = mid + 1 } else { hi = mid - 1 }
            }
            return -1
        }

        func insertChild(_ b: UInt8, _ childIdx: Int) {
            var pos = 0
            while pos < keys.count && keys[pos] < b { pos += 1 }
            keys.insert(b, at: pos)
            children.insert(childIdx, at: pos)
        }
    }

    private enum NormMode {
        case none
        case nfc
        case nfkc
    }

    private enum PreTokMode {
        case none
        case byteLevel(addPrefixSpace: Bool, useRegex: Bool)
        case metaspace(replacement: Character, addPrefixSpace: Bool)
        case whitespace
    }

    private enum DecoderMode {
        case plain
        case byteLevel
        case metaspace(replacement: Character, addPrefixSpace: Bool)
    }

    private enum ModelKind {
        case unigram(nodes: [TrieNode], minScore: Double)
        case bpe(merges: [String: Int])
    }

    private let vocab: [String: Int]
    private let idToToken: [String]
    private let model: ModelKind
    private let specialIds: Set<Int>
    private let unkId: Int?
    private let normMode: NormMode
    private let preTok: PreTokMode
    private let decoder: DecoderMode
    private let byteEncoder: [Unicode.Scalar]
    private let byteDecoder: [Unicode.Scalar: UInt8]

    private init(
        vocab: [String: Int],
        idToToken: [String],
        model: ModelKind,
        specialIds: Set<Int>,
        unkId: Int?,
        normMode: NormMode,
        preTok: PreTokMode,
        decoder: DecoderMode,
        byteEncoder: [Unicode.Scalar],
        byteDecoder: [Unicode.Scalar: UInt8]
    ) {
        self.vocab = vocab
        self.idToToken = idToToken
        self.model = model
        self.specialIds = specialIds
        self.unkId = unkId
        self.normMode = normMode
        self.preTok = preTok
        self.decoder = decoder
        self.byteEncoder = byteEncoder
        self.byteDecoder = byteDecoder
    }

    public static func fromFile(url: URL) throws -> ByakaranTokenizer {
        let data = try Data(contentsOf: url)
        return try fromJsonData(data)
    }

    public static func fromJsonString(_ raw: String) throws -> ByakaranTokenizer {
        guard let data = raw.data(using: .utf8) else {
            throw ByakaranTokenizerError.invalidJson("Invalid UTF-8")
        }
        return try fromJsonData(data)
    }

    public static func fromJsonData(_ data: Data) throws -> ByakaranTokenizer {
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let modelObj = root["model"] as? [String: Any] else {
            throw ByakaranTokenizerError.invalidJson("Missing root or model object")
        }

        let modelType = (modelObj["type"] as? String) ?? ""
        let vocabRaw = modelObj["vocab"]

        var vocab: [String: Int] = [:]
        var idToToken: [String] = []
        let model: ModelKind

        if modelType == "Unigram" || vocabRaw is [Any] {
            guard let arr = vocabRaw as? [[Any]] else {
                throw ByakaranTokenizerError.invalidJson("Unigram vocab must be array of [piece, score]")
            }
            vocab.reserveCapacity(arr.count * 2)
            idToToken.reserveCapacity(arr.count + 8)
            var nodes: [TrieNode] = [TrieNode()]
            nodes.reserveCapacity(arr.count * 2)
            var minScore = 0.0

            for (id, entry) in arr.enumerated() {
                guard entry.count >= 2,
                      let piece = entry[0] as? String,
                      let scoreNum = entry[1] as? NSNumber else {
                    throw ByakaranTokenizerError.invalidJson("Invalid Unigram entry at \(id)")
                }
                let score = scoreNum.doubleValue
                idToToken.append(piece)
                if vocab[piece] == nil { vocab[piece] = id }
                if !piece.isEmpty {
                    var nodeIdx = 0
                    for b in piece.utf8 {
                        let next = nodes[nodeIdx].findChild(b)
                        if next >= 0 {
                            nodeIdx = next
                        } else {
                            let newId = nodes.count
                            nodes.append(TrieNode())
                            nodes[nodeIdx].insertChild(b, newId)
                            nodeIdx = newId
                        }
                    }
                    if !nodes[nodeIdx].hasValue || score > nodes[nodeIdx].score {
                        nodes[nodeIdx].tokenId = id
                        nodes[nodeIdx].score = score
                        nodes[nodeIdx].hasValue = true
                    }
                }
                if score < minScore { minScore = score }
            }
            model = .unigram(nodes: nodes, minScore: minScore)
        } else {
            guard let obj = vocabRaw as? [String: NSNumber] else {
                throw ByakaranTokenizerError.invalidJson("BPE vocab must be object")
            }
            var maxId = -1
            for (k, v) in obj {
                let id = v.intValue
                vocab[k] = id
                if id > maxId { maxId = id }
            }
            idToToken = Array(repeating: "", count: max(maxId + 1, 0))
            for (k, id) in vocab where id >= 0 && id < idToToken.count {
                idToToken[id] = k
            }
            var merges: [String: Int] = [:]
            if let mergesArr = modelObj["merges"] as? [Any] {
                for (rank, entry) in mergesArr.enumerated() {
                    if let s = entry as? String {
                        merges[s] = rank
                    } else if let pair = entry as? [String], pair.count == 2 {
                        merges["\(pair[0]) \(pair[1])"] = rank
                    }
                }
            }
            model = .bpe(merges: merges)
        }

        var specialIds: Set<Int> = [consicaEndOfTextId, consicaPadId, consicaBosId, consicaEosId]
        if let addedArr = root["added_tokens"] as? [[String: Any]] {
            for obj in addedArr {
                guard let id = (obj["id"] as? NSNumber)?.intValue else { continue }
                let content = (obj["content"] as? String) ?? ""
                let special = (obj["special"] as? Bool) ?? false
                while idToToken.count <= id { idToToken.append("") }
                idToToken[id] = content
                if vocab[content] == nil { vocab[content] = id }
                if special || id >= consicaEndOfTextId { specialIds.insert(id) }
            }
        }

        let unkId: Int? = (modelObj["unk_id"] as? NSNumber)?.intValue
            ?? (modelObj["unk_token"] as? String).flatMap { vocab[$0] }
        let normMode = detectNormMode(root["normalizer"])
        let preTok = detectPreTok(root["pre_tokenizer"])
        let decoder = detectDecoder(root["decoder"])
        let (byteEncoder, byteDecoder) = buildGpt2ByteTables()

        return ByakaranTokenizer(
            vocab: vocab,
            idToToken: idToToken,
            model: model,
            specialIds: specialIds,
            unkId: unkId,
            normMode: normMode,
            preTok: preTok,
            decoder: decoder,
            byteEncoder: byteEncoder,
            byteDecoder: byteDecoder
        )
    }

    public func encode(_ text: String) -> [Int] {
        guard !text.isEmpty else { return [] }
        let norm: String
        switch normMode {
        case .none: norm = text
        case .nfc: norm = text.precomposedStringWithCanonicalMapping
        case .nfkc: norm = text.precomposedStringWithCompatibilityMapping
        }

        var out: [Int] = []
        switch preTok {
        case .byteLevel(let addPrefixSpace, _):
            let s = (addPrefixSpace && !norm.hasPrefix(" ")) ? (" " + norm) : norm
            encodePiece(mapToByteLevel(s), into: &out)
        case .metaspace(let rep, let addPrefixSpace):
            let replaced = norm.replacingOccurrences(of: " ", with: String(rep))
            let s = (addPrefixSpace && !replaced.hasPrefix(String(rep))) ? (String(rep) + replaced) : replaced
            encodePiece(s, into: &out)
        case .whitespace:
            for part in norm.split(whereSeparator: { $0.isWhitespace }) {
                encodePiece(String(part), into: &out)
            }
        case .none:
            encodePiece(norm, into: &out)
        }
        return out
    }

    public func encodeWrapped(
        _ text: String,
        bosId: Int = consicaBosId,
        eosId: Int = consicaEosId,
        maxInputTokens: Int = defaultMaxInputTokens
    ) -> [Int] {
        let ids = encode(text)
        let take = min(ids.count, maxInputTokens)
        var wrapped: [Int] = []
        wrapped.reserveCapacity(take + 2)
        wrapped.append(bosId)
        wrapped.append(contentsOf: ids[0..<take])
        wrapped.append(eosId)
        return wrapped
    }

    public func decode(_ ids: [Int], skipSpecial: Bool = true) -> String {
        decodeWithSpans(ids, skipSpecial: skipSpecial).0
    }

    public func decodeWithSpans(_ ids: [Int], skipSpecial: Bool = true) -> (String, [(Int, Int)]) {
        var pieces = ""
        var piecesByteLen = 0
        var rawBytes: [UInt8] = []
        var rawSpans: [(Int, Int)] = []
        rawSpans.reserveCapacity(ids.count)

        func flushBytes() {
            if !rawBytes.isEmpty {
                let s = String(decoding: rawBytes, as: UTF8.self)
                pieces.append(s)
                piecesByteLen += s.utf8.count
                rawBytes.removeAll(keepingCapacity: true)
            }
        }

        for id in ids {
            if skipSpecial && specialIds.contains(id) { continue }
            guard id >= 0 && id < idToToken.count else {
                let cur = piecesByteLen + rawBytes.count
                rawSpans.append((cur, cur))
                continue
            }
            let tok = idToToken[id]
            let start = piecesByteLen + rawBytes.count
            switch decoder {
            case .byteLevel:
                for scalar in tok.unicodeScalars {
                    if let b = byteDecoder[scalar] {
                        rawBytes.append(b)
                    } else {
                        flushBytes()
                        let s = String(scalar)
                        pieces.append(s)
                        piecesByteLen += s.utf8.count
                    }
                }
            case .metaspace, .plain:
                flushBytes()
                pieces.append(tok)
                piecesByteLen += tok.utf8.count
            }
            let end = piecesByteLen + rawBytes.count
            rawSpans.append((start, end))
        }
        flushBytes()

        let maxLen = pieces.utf8.count
        let clamped = rawSpans.map { (min($0.0, maxLen), min($0.1, maxLen)) }
        return (pieces, clamped)
    }

    public func tokenByteSpansInText(_ text: String, contentIds: [Int]) -> [(Int, Int)] {
        let (decoded, spans) = decodeWithSpans(contentIds, skipSpecial: false)
        if text == decoded || text.hasPrefix(decoded) {
            return spans
        }
        let maxLen = text.utf8.count
        return spans.map { (min($0.0, maxLen), min($0.1, maxLen)) }
    }

    private func mapToByteLevel(_ s: String) -> String {
        var scalars = String.UnicodeScalarView()
        scalars.reserveCapacity(s.utf8.count)
        for b in s.utf8 {
            scalars.append(byteEncoder[Int(b)])
        }
        return String(scalars)
    }

    private func encodePiece(_ piece: String, into out: inout [Int]) {
        guard !piece.isEmpty else { return }
        switch model {
        case .unigram(let nodes, let minScore):
            encodeUnigram(piece, nodes: nodes, minScore: minScore, into: &out)
        case .bpe(let merges):
            encodeBpe(piece, merges: merges, into: &out)
        }
    }

    private func encodeUnigram(_ piece: String, nodes: [TrieNode], minScore: Double, into out: inout [Int]) {
        let bytes = Array(piece.utf8)
        let n = bytes.count
        var bestScore = Array(repeating: -Double.infinity, count: n + 1)
        var bestPrev = Array(repeating: 0, count: n + 1)
        var bestId = Array(repeating: -1, count: n + 1)
        bestScore[0] = 0.0
        let unkPenalty = minScore - 10.0

        for i in 0..<n {
            let base = bestScore[i]
            if base == -Double.infinity { continue }
            var nodeIdx = 0
            var matched = false
            for j in i..<n {
                let next = nodes[nodeIdx].findChild(bytes[j])
                if next < 0 { break }
                nodeIdx = next
                if nodes[nodeIdx].hasValue {
                    matched = true
                    let cand = base + nodes[nodeIdx].score
                    if cand > bestScore[j + 1] {
                        bestScore[j + 1] = cand
                        bestPrev[j + 1] = i
                        bestId[j + 1] = nodes[nodeIdx].tokenId
                    }
                }
            }
            if !matched {
                // Advance one UTF-8 scalar
                var step = 1
                let lead = bytes[i]
                if lead >= 0xF0 { step = 4 }
                else if lead >= 0xE0 { step = 3 }
                else if lead >= 0xC0 { step = 2 }
                let end = min(i + step, n)
                let cand = base + unkPenalty
                if cand > bestScore[end] {
                    bestScore[end] = cand
                    bestPrev[end] = i
                    bestId[end] = unkId ?? -1
                }
            }
        }

        var rev: [Int] = []
        var pos = n
        while pos > 0 {
            let id = bestId[pos]
            if id >= 0 { rev.append(id) }
            pos = bestPrev[pos]
        }
        for id in rev.reversed() {
            out.append(id)
        }
    }

    private func encodeBpe(_ piece: String, merges: [String: Int], into out: inout [Int]) {
        var syms = piece.map { String($0) }
        while syms.count > 1 {
            var bestRank = Int.max
            var bestIdx = -1
            for i in 0..<(syms.count - 1) {
                if let r = merges["\(syms[i]) \(syms[i + 1])"], r < bestRank {
                    bestRank = r
                    bestIdx = i
                }
            }
            if bestIdx < 0 { break }
            syms[bestIdx] = syms[bestIdx] + syms[bestIdx + 1]
            syms.remove(at: bestIdx + 1)
        }
        for s in syms {
            if let id = vocab[s] {
                out.append(id)
            } else if let u = unkId {
                out.append(u)
            }
        }
    }

    public static func buildGpt2ByteTables() -> ([Unicode.Scalar], [Unicode.Scalar: UInt8]) {
        var bs: [Int] = []
        bs.reserveCapacity(256)
        for b in 33...126 { bs.append(b) }
        for b in 0xA1...0xAC { bs.append(b) }
        for b in 0xAE...0xFF { bs.append(b) }
        var cs = bs
        var n = 0
        for b in 0...255 where !bs.contains(b) {
            bs.append(b)
            cs.append(256 + n)
            n += 1
        }
        var enc = Array(repeating: Unicode.Scalar(0)!, count: 256)
        var dec: [Unicode.Scalar: UInt8] = [:]
        dec.reserveCapacity(256)
        for i in 0..<bs.count {
            let scalar = Unicode.Scalar(cs[i])!
            enc[bs[i]] = scalar
            dec[scalar] = UInt8(bs[i])
        }
        return (enc, dec)
    }

    private static func detectNormMode(_ raw: Any?) -> NormMode {
        guard let obj = raw as? [String: Any], let t = obj["type"] as? String else { return .none }
        switch t {
        case "NFC": return .nfc
        case "NFKC": return .nfkc
        case "Sequence":
            if let arr = obj["normalizers"] as? [Any] {
                for item in arr {
                    let m = detectNormMode(item)
                    if m != .none { return m }
                }
            }
            return .none
        default: return .none
        }
    }

    private static func detectPreTok(_ raw: Any?) -> PreTokMode {
        guard let obj = raw as? [String: Any], let t = obj["type"] as? String else { return .none }
        switch t {
        case "ByteLevel":
            return .byteLevel(
                addPrefixSpace: (obj["add_prefix_space"] as? Bool) ?? false,
                useRegex: (obj["use_regex"] as? Bool) ?? true
            )
        case "Metaspace":
            let rep = (obj["replacement"] as? String)?.first ?? "▁"
            return .metaspace(replacement: rep, addPrefixSpace: (obj["add_prefix_space"] as? Bool) ?? true)
        case "Whitespace", "WhitespaceSplit":
            return .whitespace
        case "Sequence":
            if let arr = obj["pretokenizers"] as? [Any] {
                for item in arr {
                    let m = detectPreTok(item)
                    if case .none = m { continue }
                    return m
                }
            }
            return .none
        default: return .none
        }
    }

    private static func detectDecoder(_ raw: Any?) -> DecoderMode {
        guard let obj = raw as? [String: Any], let t = obj["type"] as? String else { return .plain }
        switch t {
        case "ByteLevel": return .byteLevel
        case "Metaspace":
            let rep = (obj["replacement"] as? String)?.first ?? "▁"
            return .metaspace(replacement: rep, addPrefixSpace: (obj["add_prefix_space"] as? Bool) ?? true)
        case "Sequence":
            if let arr = obj["decoders"] as? [Any] {
                for item in arr {
                    let m = detectDecoder(item)
                    if case .plain = m { continue }
                    return m
                }
            }
            return .plain
        default: return .plain
        }
    }
}
