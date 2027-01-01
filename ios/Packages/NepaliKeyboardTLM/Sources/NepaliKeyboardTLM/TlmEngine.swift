import Foundation

/// Phonetic skeleton keys matching `Keys` in `TlmEngine.kt`.
public enum TlmKeys {
    private static let dc: [UnicodeScalar: String] = [
        "क": "k", "ख": "K", "ग": "g", "घ": "G", "ङ": "n", "च": "C", "छ": "C", "ज": "j", "झ": "Z", "ञ": "n",
        "ट": "t", "ठ": "T", "ड": "d", "ढ": "D", "ण": "n", "त": "t", "थ": "T", "द": "d", "ध": "D", "न": "n",
        "प": "p", "फ": "P", "ब": "b", "भ": "B", "म": "m", "य": "y", "र": "r", "ल": "l", "व": "b", "श": "s",
        "ष": "s", "स": "s", "ह": "h", "ळ": "l",
    ]
    private static let dv: [UnicodeScalar: String] = [
        "अ": "a", "आ": "a", "इ": "i", "ई": "i", "उ": "u", "ऊ": "u", "ऋ": "ri", "ए": "e", "ऐ": "ai", "ओ": "o", "औ": "au",
        "ा": "a", "ि": "i", "ी": "i", "ु": "u", "ू": "u", "ृ": "ri", "े": "e", "ै": "ai", "ो": "o", "ौ": "au", "ॉ": "o",
    ]
    private static let lab: Set<UnicodeScalar> = ["प", "फ", "ब", "भ", "म"]
    private static let nuk: [(String, String)] = [
        ("\u{0915}\u{093C}", "क"), ("\u{0916}\u{093C}", "ख"), ("\u{0917}\u{093C}", "ग"),
        ("\u{091C}\u{093C}", "ज"), ("\u{0921}\u{093C}", "ड"), ("\u{0922}\u{093C}", "ढ"), ("\u{092B}\u{093C}", "फ"),
        ("\u{0958}", "क"), ("\u{0959}", "ख"), ("\u{095A}", "ग"),
        ("\u{095B}", "ज"), ("\u{095C}", "ड"), ("\u{095D}", "ढ"), ("\u{095E}", "फ"),
    ]

    private static func nfc(_ s: String) -> String {
        s.precomposedStringWithCanonicalMapping
    }

    private static func finish(_ s: String) -> String {
        let bytes = Array(s.utf8)
        guard !bytes.isEmpty else { return s }
        var out: [UInt8] = []
        out.reserveCapacity(bytes.count)
        out.append(bytes[0])
        for i in 1..<bytes.count {
            let c = bytes[i]
            if c == UInt8(ascii: "a") { continue }
            if out.last != c { out.append(c) }
        }
        return String(decoding: out, as: UTF8.self)
    }

    private static func hasNukta(_ w: String) -> Bool {
        for sc in w.unicodeScalars {
            let v = sc.value
            if v == 0x093C || (v >= 0x0958 && v <= 0x095F) { return true }
        }
        return false
    }

    public static func dkey(_ w0: String) -> String {
        var w = nfc(w0)
        if w.scalarContains("्") {
            w = w.scalarReplacing("क्ष", with: "C").scalarReplacing("ज्ञ", with: "J")
        }
        if hasNukta(w) {
            for (a, b) in nuk {
                w = w.scalarReplacing(a, with: b)
            }
        }
        let scalars = Array(w.unicodeScalars)
        var sb = ""
        sb.reserveCapacity(scalars.count + 2)
        for i in 0..<scalars.count {
            let ch = scalars[i]
            if let mapped = dc[ch] {
                sb.append(mapped)
                continue
            }
            if let mapped = dv[ch] {
                sb.append(mapped)
            } else if ch == "ं" || ch == "ँ" {
                let isLab = (i + 1 < scalars.count) && lab.contains(scalars[i + 1])
                sb.append(isLab ? "m" : "n")
            } else if ch == "ः" {
                sb.append("h")
            } else if ch == "C" || ch == "J" {
                sb.append(Character(ch))
            }
        }
        return finish(sb)
    }

    public static func rkey(_ r: String) -> String {
        let utf8 = r.utf8
        if utf8.isEmpty { return "" }
        var hasLetter = false
        for b in utf8 {
            if (b >= UInt8(ascii: "a") && b <= UInt8(ascii: "z")) ||
                (b >= UInt8(ascii: "A") && b <= UInt8(ascii: "Z")) {
                hasLetter = true
                break
            }
        }
        guard hasLetter else { return "" }

        // Filter to lowercase ASCII letters (plus '6' since hasLetter is true)
        // and collapse runs of 3+ identical lowercase ASCII letters to one byte.
        var clean: [UInt8] = []
        clean.reserveCapacity(utf8.count)
        var runByte: UInt8 = 0
        var runLen = 0
        for raw in utf8 {
            let b: UInt8
            if raw >= UInt8(ascii: "a") && raw <= UInt8(ascii: "z") {
                b = raw
            } else if raw >= UInt8(ascii: "A") && raw <= UInt8(ascii: "Z") {
                b = raw &+ 32
            } else if raw == UInt8(ascii: "6") {
                b = raw
            } else {
                continue
            }
            if b >= UInt8(ascii: "a") && b <= UInt8(ascii: "z") {
                if b == runByte {
                    runLen += 1
                    if runLen == 3 {
                        clean.removeLast()
                    } else if runLen < 3 {
                        clean.append(b)
                    }
                } else {
                    runByte = b
                    runLen = 1
                    clean.append(b)
                }
            } else {
                runByte = 0
                runLen = 0
                clean.append(b)
            }
        }
        let n = clean.count
        if n == 0 { return "" }

        var out: [UInt8] = []
        out.reserveCapacity(n)
        func emit(_ byte: UInt8) {
            if out.isEmpty {
                out.append(byte)
            } else if byte != UInt8(ascii: "a") && out[out.count - 1] != byte {
                out.append(byte)
            }
        }

        var i = 0
        while i < n {
            let c0 = clean[i]
            let c1: UInt8 = (i + 1 < n) ? clean[i + 1] : 0
            let c2: UInt8 = (i + 2 < n) ? clean[i + 2] : 0
            let c3: UInt8 = (i + 3 < n) ? clean[i + 3] : 0
            if c0 == UInt8(ascii: "k") && c1 == UInt8(ascii: "s") && c2 == UInt8(ascii: "h") && c3 == UInt8(ascii: "y") {
                emit(UInt8(ascii: "C")); i += 4
            } else if c0 == UInt8(ascii: "k") && c1 == UInt8(ascii: "s") && c2 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "C")); i += 3
            } else if c0 == UInt8(ascii: "c") && c1 == UInt8(ascii: "h") && c2 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "C")); i += 3
            } else if c0 == UInt8(ascii: "c") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "C")); i += 2
            } else if c0 == UInt8(ascii: "g") && c1 == UInt8(ascii: "n") && c2 == UInt8(ascii: "y") {
                emit(UInt8(ascii: "J")); i += 3
            } else if c0 == UInt8(ascii: "g") && c1 == UInt8(ascii: "y") {
                emit(UInt8(ascii: "J")); i += 2
            } else if c0 == UInt8(ascii: "j") && c1 == UInt8(ascii: "n") && c2 == UInt8(ascii: "y") {
                emit(UInt8(ascii: "J")); i += 3
            } else if c0 == UInt8(ascii: "j") && c1 == UInt8(ascii: "n") {
                emit(UInt8(ascii: "J")); i += 2
            } else if c0 == UInt8(ascii: "s") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "s")); i += 2
            } else if c0 == UInt8(ascii: "k") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "K")); i += 2
            } else if c0 == UInt8(ascii: "g") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "G")); i += 2
            } else if c0 == UInt8(ascii: "t") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "T")); i += 2
            } else if c0 == UInt8(ascii: "d") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "D")); i += 2
            } else if c0 == UInt8(ascii: "p") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "P")); i += 2
            } else if c0 == UInt8(ascii: "b") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "B")); i += 2
            } else if c0 == UInt8(ascii: "j") && c1 == UInt8(ascii: "h") {
                emit(UInt8(ascii: "Z")); i += 2
            } else if c0 == UInt8(ascii: "e") && c1 == UInt8(ascii: "e") {
                emit(UInt8(ascii: "i")); i += 2
            } else if c0 == UInt8(ascii: "i") && c1 == UInt8(ascii: "i") {
                emit(UInt8(ascii: "i")); i += 2
            } else if c0 == UInt8(ascii: "o") && c1 == UInt8(ascii: "o") {
                emit(UInt8(ascii: "u")); i += 2
            } else if c0 == UInt8(ascii: "u") && c1 == UInt8(ascii: "u") {
                emit(UInt8(ascii: "u")); i += 2
            } else if c0 == UInt8(ascii: "k") && c1 == UInt8(ascii: "s") {
                emit(UInt8(ascii: "C")); i += 2
            } else {
                let mapped: UInt8
                switch c0 {
                case UInt8(ascii: "x"), UInt8(ascii: "c"), UInt8(ascii: "6"):
                    mapped = UInt8(ascii: "C")
                case UInt8(ascii: "f"):
                    mapped = UInt8(ascii: "P")
                case UInt8(ascii: "w"), UInt8(ascii: "v"):
                    mapped = UInt8(ascii: "b")
                case UInt8(ascii: "z"):
                    mapped = UInt8(ascii: "j")
                case UInt8(ascii: "q"):
                    mapped = UInt8(ascii: "k")
                default:
                    mapped = c0
                }
                emit(mapped)
                i += 1
            }
        }
        return String(decoding: out, as: UTF8.self)
    }

    public static func nokey(_ k: String) -> String {
        k.scalarReplacing("n", with: "")
    }

    public static func hdkey(_ w0: String) -> String {
        let w = nfc(w0)
        var scalars: [UnicodeScalar] = []
        scalars.reserveCapacity(w.unicodeScalars.count)
        var hasHalant = false
        for ch in w.unicodeScalars {
            switch ch {
            case "ी": scalars.append("ि")
            case "ू": scalars.append("ु")
            case "ई": scalars.append("इ")
            case "ऊ": scalars.append("उ")
            case "ँ": scalars.append("ं")
            case "श", "ष": scalars.append("स")
            case "्":
                hasHalant = true
                scalars.append(ch)
            default:
                scalars.append(ch)
            }
        }
        if !hasHalant {
            return String(String.UnicodeScalarView(scalars))
        }
        var out: [UnicodeScalar] = []
        out.reserveCapacity(scalars.count)
        var i = 0
        while i < scalars.count {
            let c = scalars[i]
            if i + 1 < scalars.count && scalars[i + 1] == "्" && (c == "ङ" || c == "ञ" || c == "ण" || c == "न") {
                out.append("ं")
                i += 2
            } else {
                out.append(c)
                i += 1
            }
        }
        return String(String.UnicodeScalarView(out))
    }
}

/// Abstract lexicon interface decoupling `HybridEngine` from eager heap dictionaries.
public protocol TlmLexiconProtocol: AnyObject, Sendable {
    func frequency(of word: String) -> Int?
    func fullWords(for key: String, limit: Int) -> [String]
    func nnWords(for key: String, limit: Int) -> [String]
    func snapWord(for key: String) -> String?
    func completions(key: String, n: Int) -> [String]
    func forEachTopWords(limit: Int, _ body: (String, Int) -> Void)
}

public enum TlmLexiconError: Error, CustomStringConvertible, Equatable {
    case truncated
    case invalidHeader
    case checksumMismatch(expected: UInt32, actual: UInt32)
    case sourceFingerprintMismatch
    case malformedData(String)

    public var description: String {
        switch self {
        case .truncated:
            return "Truncated binary lexicon"
        case .invalidHeader:
            return "Unsupported binary lexicon header (expected TLX1)"
        case .checksumMismatch(let expected, let actual):
            return "Invalid binary lexicon checksum (expected \(expected), got \(actual))"
        case .sourceFingerprintMismatch:
            return "Binary lexicon fingerprint mismatch with source TSV"
        case .malformedData(let reason):
            return "Malformed binary lexicon: \(reason)"
        }
    }
}

/// Word frequency lexicon indexed by phonetic skeletons (port of `TlmLexicon`).
public final class TlmLexicon: TlmLexiconProtocol, @unchecked Sendable {
    private static let maxEntries = 2_000_000

    public private(set) var freq: [String: Int] = [:]
    public private(set) var full: [String: [String]] = [:]
    public private(set) var nn: [String: [String]] = [:]
    public private(set) var snap: [String: String] = [:]
    public let sortedKeys: [String]

    public init(text: String) {
        let estimatedWords = max(16, text.utf8.count / 24)
        var rows: [(String, Int)] = []
        rows.reserveCapacity(estimatedWords)
        var freqMap: [String: Int] = [:]
        freqMap.reserveCapacity(estimatedWords)

        text.enumerateLines { line, _ in
            guard let tab = line.firstIndex(of: "\t") else { return }
            let word = String(line[..<tab])
            let restStart = line.index(after: tab)
            let countSub: Substring
            if let tab2 = line[restStart...].firstIndex(of: "\t") {
                countSub = line[restStart..<tab2]
            } else {
                countSub = line[restStart...]
            }
            guard let c = Int(countSub) else { return }
            freqMap[word] = c
            rows.append((word, c))
        }
        self.freq = freqMap

        rows.sort { a, b in
            if a.1 != b.1 { return a.1 > b.1 }
            return a.0.utf16LessThan(b.0)
        }

        let estimatedKeys = max(16, (rows.count * 2) / 3)
        full.reserveCapacity(estimatedKeys)
        nn.reserveCapacity(estimatedKeys)
        snap.reserveCapacity(max(16, (rows.count * 4) / 5))

        for (w, _) in rows {
            let k = TlmKeys.dkey(w)
            full[k, default: []].append(w)
            let nk = TlmKeys.nokey(k)
            nn[nk, default: []].append(w)
            let hk = TlmKeys.hdkey(w)
            if snap[hk] == nil {
                snap[hk] = w
            }
        }

        self.sortedKeys = full.keys.sorted { $0.utf16LessThan($1) }
    }

    /// Loads a pre-compiled `TLX1` binary lexicon index directly into pre-sized collections
    /// without TSV string decoding, tuple sorting, or phonetic key derivation.
    public init(
        tlx1Data data: Data,
        expectedSourceSize: Int? = nil,
        expectedSourceCRC32: UInt32? = nil
    ) throws {
        guard data.count >= 16 else {
            throw TlmLexiconError.truncated
        }

        let parsed: (
            freq: [String: Int],
            full: [String: [String]],
            nn: [String: [String]],
            snap: [String: String],
            sortedKeys: [String]
        ) = try data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else {
                throw TlmLexiconError.truncated
            }
            let total = raw.count
            guard base[0] == UInt8(ascii: "T"),
                  base[1] == UInt8(ascii: "L"),
                  base[2] == UInt8(ascii: "X"),
                  base[3] == UInt8(ascii: "1") else {
                throw TlmLexiconError.invalidHeader
            }

            let limit = total - 4
            let storedCrc = Self.readUInt32LE(base, at: limit)
            var crc = TlmCRC32()
            crc.update(base, count: limit)
            guard storedCrc == crc.value else {
                throw TlmLexiconError.checksumMismatch(expected: crc.value, actual: storedCrc)
            }

            let sourceSize = Int(Self.readUInt32LE(base, at: 4))
            let sourceCrc = Self.readUInt32LE(base, at: 8)
            if let expSize = expectedSourceSize, sourceSize != expSize {
                throw TlmLexiconError.sourceFingerprintMismatch
            }
            if let expCrc = expectedSourceCRC32, sourceCrc != expCrc {
                throw TlmLexiconError.sourceFingerprintMismatch
            }

            var pos = 12

            func readVarInt() throws -> Int {
                guard pos < limit else {
                    throw TlmLexiconError.malformedData("truncated varint")
                }
                let b0 = base[pos]
                pos += 1
                if (b0 & 0x80) == 0 {
                    return Int(b0)
                }
                var result = Int(b0 & 0x7F)
                var shift = 7
                while true {
                    guard pos < limit, shift <= 28 else {
                        throw TlmLexiconError.malformedData("malformed varint")
                    }
                    let b = base[pos]
                    pos += 1
                    result |= Int(b & 0x7F) << shift
                    if (b & 0x80) == 0 {
                        return result
                    }
                    shift += 7
                }
            }

            func readUTF8(_ len: Int) throws -> String {
                guard len >= 0, pos + len <= limit else {
                    throw TlmLexiconError.malformedData("string length out of bounds")
                }
                let buf = UnsafeBufferPointer(start: base.advanced(by: pos), count: len)
                let s = String(decoding: buf, as: UTF8.self)
                pos += len
                return s
            }

            let wordCount = try readVarInt()
            guard (0...Self.maxEntries).contains(wordCount) else {
                throw TlmLexiconError.malformedData("invalid word count \(wordCount)")
            }

            var words: [String] = []
            words.reserveCapacity(wordCount)
            var freqMap: [String: Int] = [:]
            freqMap.reserveCapacity(wordCount)

            if wordCount > 0 {
                var curFreq = try readVarInt()
                for i in 0..<wordCount {
                    let w = try readUTF8(try readVarInt())
                    if i > 0 {
                        curFreq -= try readVarInt()
                    }
                    words.append(w)
                    freqMap[w] = curFreq
                }
            }

            let fullCount = try readVarInt()
            let nnCount = try readVarInt()
            guard (0...Self.maxEntries).contains(fullCount),
                  (0...Self.maxEntries).contains(nnCount) else {
                throw TlmLexiconError.malformedData("invalid index counts full=\(fullCount) nn=\(nnCount)")
            }

            var fullMap: [String: [String]] = [:]
            fullMap.reserveCapacity(fullCount)
            var nnMap: [String: [String]] = [:]
            nnMap.reserveCapacity(nnCount)
            var keys: [String] = []
            keys.reserveCapacity(fullCount)

            for _ in 0..<fullCount {
                let key = try readUTF8(try readVarInt())
                keys.append(key)
                let sizeAndFlag = try readVarInt()
                let sameAsNn = (sizeAndFlag & 1) != 0
                let bucketSize = sizeAndFlag >> 1
                var list: [String] = []
                list.reserveCapacity(bucketSize)
                var prev = 0
                for _ in 0..<bucketSize {
                    let wid = prev + (try readVarInt())
                    guard wid >= 0, wid < wordCount else {
                        throw TlmLexiconError.malformedData("word id out of bounds: \(wid)")
                    }
                    list.append(words[wid])
                    prev = wid
                }
                fullMap[key] = list
                if sameAsNn {
                    nnMap[key] = list
                }
            }

            let extraNnCount = try readVarInt()
            guard (0...nnCount).contains(extraNnCount) else {
                throw TlmLexiconError.malformedData("invalid extra nn count \(extraNnCount)")
            }
            for _ in 0..<extraNnCount {
                let key = try readUTF8(try readVarInt())
                let bucketSize = try readVarInt()
                var list: [String] = []
                list.reserveCapacity(bucketSize)
                var prev = 0
                for _ in 0..<bucketSize {
                    let wid = prev + (try readVarInt())
                    guard wid >= 0, wid < wordCount else {
                        throw TlmLexiconError.malformedData("word id out of bounds: \(wid)")
                    }
                    list.append(words[wid])
                    prev = wid
                }
                nnMap[key] = list
            }

            let snapCount = try readVarInt()
            guard (0...wordCount).contains(snapCount) else {
                throw TlmLexiconError.malformedData("invalid snap count \(snapCount)")
            }
            var snapMap: [String: String] = [:]
            snapMap.reserveCapacity(snapCount)
            var prevWid = -1
            for _ in 0..<snapCount {
                let wid = prevWid + 1 + (try readVarInt())
                guard wid >= 0, wid < wordCount else {
                    throw TlmLexiconError.malformedData("snap word id out of bounds: \(wid)")
                }
                prevWid = wid
                let word = words[wid]
                let keyLen = try readVarInt()
                let key = (keyLen == 0) ? word : (try readUTF8(keyLen))
                snapMap[key] = word
            }

            guard pos == limit else {
                throw TlmLexiconError.malformedData("unexpected trailing bytes (\(pos) != \(limit))")
            }

            return (freqMap, fullMap, nnMap, snapMap, keys)
        }

        self.freq = parsed.freq
        self.full = parsed.full
        self.nn = parsed.nn
        self.snap = parsed.snap
        self.sortedKeys = parsed.sortedKeys
    }

    /// Encodes this lexicon into the versioned `TLX1` binary format byte-compatible
    /// with Android `TlmEngine.kt` and `tools/pack_lexicon.py`.
    public func encodeTlx1(sourceSize: Int, sourceCRC32: UInt32) -> Data {
        var rows: [(String, Int)] = []
        rows.reserveCapacity(freq.count)
        for (w, f) in freq {
            rows.append((w, f))
        }
        rows.sort { a, b in
            if a.1 != b.1 { return a.1 > b.1 }
            return a.0.utf16LessThan(b.0)
        }

        var wordToId: [String: Int] = [:]
        wordToId.reserveCapacity(rows.count)
        for (i, row) in rows.enumerated() {
            wordToId[row.0] = i
        }

        let initialCapacity = sourceSize > 0 ? max(1024, sourceSize * 2) : 4096
        var out = Data()
        out.reserveCapacity(initialCapacity)

        func writeUInt32LE(_ v: UInt32) {
            out.append(UInt8(v & 0xFF))
            out.append(UInt8((v >> 8) & 0xFF))
            out.append(UInt8((v >> 16) & 0xFF))
            out.append(UInt8((v >> 24) & 0xFF))
        }

        func writeVarInt(_ v0: Int) {
            precondition(v0 >= 0, "Negative varint value: \(v0)")
            var v = UInt(v0)
            while v >= 0x80 {
                out.append(UInt8((v & 0x7F) | 0x80))
                v >>= 7
            }
            out.append(UInt8(v))
        }

        func writeUTF8(_ s: String) {
            let utf8 = s.utf8
            writeVarInt(utf8.count)
            out.append(contentsOf: utf8)
        }

        // Header: magic "TLX1" + sourceSize + sourceCRC32
        out.append(UInt8(ascii: "T"))
        out.append(UInt8(ascii: "L"))
        out.append(UInt8(ascii: "X"))
        out.append(UInt8(ascii: "1"))
        writeUInt32LE(UInt32(truncatingIfNeeded: sourceSize))
        writeUInt32LE(sourceCRC32)

        // Word table (sorted by -freq, word)
        writeVarInt(rows.count)
        if !rows.isEmpty {
            var prevFreq = rows[0].1
            writeVarInt(prevFreq)
            for i in 0..<rows.count {
                let (w, f) = rows[i]
                writeUTF8(w)
                if i > 0 {
                    writeVarInt(prevFreq - f)
                    prevFreq = f
                }
            }
        }

        // full + sortedKeys
        let sortedFullKeys = sortedKeys
        var sameAsFullKeys: Set<String> = []
        sameAsFullKeys.reserveCapacity(sortedFullKeys.count)
        for k in sortedFullKeys {
            if !k.utf8.contains(UInt8(ascii: "n")), nn[k] == full[k] {
                sameAsFullKeys.insert(k)
            }
        }
        writeVarInt(sortedFullKeys.count)
        writeVarInt(nn.count)
        for k in sortedFullKeys {
            writeUTF8(k)
            let words = full[k] ?? []
            let same = sameAsFullKeys.contains(k)
            writeVarInt((words.count << 1) | (same ? 1 : 0))
            var prev = 0
            for w in words {
                let wid = wordToId[w]!
                writeVarInt(wid - prev)
                prev = wid
            }
        }

        // Remaining nn entries not identical to full[k]
        let extraNnKeys = nn.keys.filter { !sameAsFullKeys.contains($0) }.sorted { $0.utf16LessThan($1) }
        writeVarInt(extraNnKeys.count)
        for k in extraNnKeys {
            writeUTF8(k)
            let words = nn[k] ?? []
            writeVarInt(words.count)
            var prev = 0
            for w in words {
                let wid = wordToId[w]!
                writeVarInt(wid - prev)
                prev = wid
            }
        }

        // snap entries ordered by ascending wordId
        var snapEntries: [(String, Int)] = []
        snapEntries.reserveCapacity(snap.count)
        for (k, w) in snap {
            snapEntries.append((k, wordToId[w]!))
        }
        snapEntries.sort { $0.1 < $1.1 }
        writeVarInt(snapEntries.count)
        var prevWid = -1
        for (k, wid) in snapEntries {
            writeVarInt(wid - prevWid - 1)
            prevWid = wid
            if k == rows[wid].0 {
                writeVarInt(0)
            } else {
                writeUTF8(k)
            }
        }

        // Footer CRC32 over all preceding bytes
        var crc = TlmCRC32()
        crc.update(out)
        writeUInt32LE(crc.value)
        return out
    }

    private static func readUInt32LE(_ base: UnsafePointer<UInt8>, at offset: Int) -> UInt32 {
        UInt32(base[offset])
            | (UInt32(base[offset + 1]) << 8)
            | (UInt32(base[offset + 2]) << 16)
            | (UInt32(base[offset + 3]) << 24)
    }

    public func frequency(of word: String) -> Int? {
        freq[word]
    }

    public func fullWords(for key: String, limit: Int) -> [String] {
        guard limit > 0, let words = full[key] else { return [] }
        return Array(words.prefix(limit))
    }

    public func nnWords(for key: String, limit: Int) -> [String] {
        guard limit > 0, let words = nn[key] else { return [] }
        return Array(words.prefix(limit))
    }

    public func snapWord(for key: String) -> String? {
        snap[key]
    }

    public func forEachTopWords(limit: Int, _ body: (String, Int) -> Void) {
        guard limit > 0, !freq.isEmpty else { return }
        var rows: [(String, Int)] = []
        rows.reserveCapacity(freq.count)
        for (w, f) in freq {
            rows.append((w, f))
        }
        rows.sort { a, b in
            if a.1 != b.1 { return a.1 > b.1 }
            return a.0.utf16LessThan(b.0)
        }
        let take = min(limit, rows.count)
        for i in 0..<take {
            body(rows[i].0, rows[i].1)
        }
    }

    public func completions(key: String, n: Int) -> [String] {
        let ks = sortedKeys
        var lo = 0
        var hi = ks.count
        while lo < hi {
            let mid = (lo + hi) >> 1
            if ks[mid].utf16LessThan(key) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        var out: [String] = []
        out.reserveCapacity(n)
        var scanned = 0
        while lo < ks.count && ks[lo].scalarStarts(with: key) && scanned < 700 {
            let k = ks[lo]
            lo += 1
            scanned += 1
            if k == key { continue }
            guard let words = full[k] else { continue }
            let limit = min(2, words.count)
            for i in 0..<limit {
                let w = words[i]
                let f = freq[w]!
                var pos = out.count
                while pos > 0 && freq[out[pos - 1]]! < f {
                    pos -= 1
                }
                if pos >= n { continue }
                if out.count == n { out.removeLast() }
                out.insert(w, at: pos)
            }
        }
        return out
    }
}

/// Hybrid scoring parameters matching `Params` in `TlmEngine.kt`.
public struct TlmParams: Sendable {
    public var lam: Double = 0.5
    public var mu: Double = 2.0
    public var direct: Double = 8.0
    public var directSent: Double = 8.0
    public var directStep: Double = 3.0
    public var snapRatio: Double = 0.1
    public var comp2Pen: Double = 2.5
    public var compPen: Double = 3.0
    public var nnPen: Double = 1.0
    public var nFull: Int = 16
    public var nNn: Int = 6
    public var nStem: Int = 4
    public var k: Int = 5
    public var snapMin: Int = 30
    public var beamThr: Double = -1.5
    public var ctxBeta: Double = 1.0
    public var ctxMargin: Double = 8.0
    public var ctxUnk: Double = 2.0
    public var ctxTemp: Double = 1.0
    public var ctxMinLp: Double = .nan
    public var joinHon: Bool = true
    public var oov: Double = 0.0
    public var oovConf: Double = 0.0
    public var confLp: Double = -0.3
    public var fmin: Int = 0
    public var gateK: Double = 0.0
    public var gateD: Double = 1.0
    public var gateHm: Double = 1.0
    public var genMax: Int = 0
    public var genPen: Double = 0.0
    public var lmMu: Double = 0.3
    public var lmSkel: Double = 0.0
    public var lmMargin: Double = 4.0
    public var lmLam: Double = 0.85
    public var shTau: Double = .nan
    public var shAtt: Double = 0.0
    public var shBeam: Double = .nan
    public var shLock: Double = 15.0
    public var altPen: Double = 1.5
    public var dfloor: Double = -1.5
    public var ftLam: Double = 0.6
    public var ftUnk: Double = -1.5
    public var ftCmp: Double = -1.5
    public var ftCmin: Int = 500
    public var ftLex: Double = 0.0
    public var ftOff: Double = 0.0
    public var ftGate: Double = 0.0
    public var ftGap: Double = 1.5

    public init() {}

    public static func fromConfig(_ dict: [String: Any]) -> TlmParams {
        var p = TlmParams()
        func dbl(_ k: String, _ def: Double) -> Double {
            if let v = dict[k] as? Double { return v }
            if let v = dict[k] as? Int { return Double(v) }
            if let v = dict[k] as? NSNumber { return v.doubleValue }
            return def
        }
        func int(_ k: String, _ def: Int) -> Int {
            if let v = dict[k] as? Int { return v }
            if let v = dict[k] as? NSNumber { return v.intValue }
            return def
        }
        func bool(_ k: String, _ def: Bool) -> Bool {
            if let v = dict[k] as? Bool { return v }
            if let v = dict[k] as? NSNumber { return v.boolValue }
            return def
        }
        p.lam = dbl("lam", p.lam)
        p.mu = dbl("mu", p.mu)
        p.direct = dbl("direct", p.direct)
        p.directSent = dbl("direct_sent", p.direct)
        p.directStep = dbl("direct_step", p.directStep)
        p.snapRatio = dbl("snap_ratio", p.snapRatio)
        p.comp2Pen = dbl("comp2_pen", p.comp2Pen)
        p.compPen = dbl("comp_pen", p.compPen)
        p.nnPen = dbl("nn_pen", p.nnPen)
        p.nFull = int("n_full", p.nFull)
        p.nNn = int("n_nn", p.nNn)
        p.nStem = int("n_stem", p.nStem)
        p.k = int("K", p.k)
        p.snapMin = int("snap_min", p.snapMin)
        p.beamThr = dbl("beam_thr", p.beamThr)
        p.ctxBeta = dbl("ctx_beta", p.ctxBeta)
        p.ctxMargin = dbl("ctx_margin", p.ctxMargin)
        p.ctxUnk = dbl("ctx_unk", p.ctxUnk)
        p.ctxTemp = dbl("ctx_temp", p.ctxTemp)
        if dict["ctx_min_lp"] != nil && !(dict["ctx_min_lp"] is NSNull) {
            p.ctxMinLp = dbl("ctx_min_lp", p.ctxMinLp)
        }
        p.joinHon = bool("join_hon", p.joinHon)
        p.oov = dbl("oov", p.oov)
        p.oovConf = dbl("oov_conf", p.oovConf)
        p.confLp = dbl("conf_lp", p.confLp)
        p.fmin = int("fmin", p.fmin)
        p.gateK = dbl("gate_k", p.gateK)
        p.gateD = dbl("gate_d", p.gateD)
        p.gateHm = dbl("gate_hm", p.gateHm)
        p.genMax = int("gen_max", p.genMax)
        p.genPen = dbl("gen_pen", p.genPen)
        p.lmMu = dbl("lm_mu", p.lmMu)
        p.lmSkel = dbl("lm_skel", p.lmSkel)
        p.lmMargin = dbl("lm_margin", p.lmMargin)
        p.lmLam = dbl("lm_lam", p.lmLam)
        p.shTau = dbl("sh_tau", p.shTau)
        p.shAtt = dbl("sh_att", p.shAtt)
        p.shBeam = dbl("sh_beam", p.shBeam)
        p.shLock = dbl("sh_lock", p.shLock)
        p.altPen = dbl("alt_pen", p.altPen)
        p.dfloor = dbl("dfloor", p.dfloor)
        p.ftLam = dbl("ft_lam", p.ftLam)
        p.ftUnk = dbl("ft_unk", p.ftUnk)
        p.ftCmp = dbl("ft_cmp", p.ftCmp)
        p.ftCmin = int("ft_cmin", p.ftCmin)
        p.ftLex = dbl("ft_lex", p.ftLex)
        p.ftOff = dbl("ft_off", p.ftOff)
        p.ftGate = dbl("ft_gate", p.ftGate)
        p.ftGap = dbl("ft_gap", p.ftGap)
        return p
    }
}

public struct TlmSeg: Equatable, Sendable {
    public var src: String
    public var out: String
    public let word: Bool
    public var alts: [String]
    public var low: Bool

    public init(src: String, out: String, word: Bool, alts: [String] = [], low: Bool = false) {
        self.src = src
        self.out = out
        self.word = word
        self.alts = alts
        self.low = low
    }
}

public struct TlmSuggestion: Equatable, Sendable {
    public let words: [String]
    public let joins: [Bool]
    public let pending: Bool

    public init(words: [String], joins: [Bool], pending: Bool = false) {
        self.words = words
        self.joins = joins
        self.pending = pending
    }
}

// MARK: - Compiled Regex Helpers

private func compileRegex(_ pattern: String) -> NSRegularExpression {
    try! NSRegularExpression(pattern: pattern, options: [])
}

private func regexMatchesWhole(_ re: NSRegularExpression, _ s: String) -> Bool {
    let ns = s as NSString
    let full = NSRange(location: 0, length: ns.length)
    guard let m = re.firstMatch(in: s, options: [], range: full) else { return false }
    return m.range.location == 0 && m.range.length == ns.length
}

private func regexContains(_ re: NSRegularExpression, _ s: String) -> Bool {
    let ns = s as NSString
    return re.firstMatch(in: s, options: [], range: NSRange(location: 0, length: ns.length)) != nil
}

private func regexReplace(_ re: NSRegularExpression, _ s: String, _ template: String) -> String {
    let ns = s as NSString
    return re.stringByReplacingMatches(in: s, options: [], range: NSRange(location: 0, length: ns.length), withTemplate: template)
}

private func regexFindAll(_ re: NSRegularExpression, _ s: String) -> [String] {
    let ns = s as NSString
    let matches = re.matches(in: s, options: [], range: NSRange(location: 0, length: ns.length))
    return matches.map { ns.substring(with: $0.range) }
}

private let NASAL_RE = compileRegex("an[sjd]")
private let NASAL_CLUSTER_RE = compileRegex("m[kgcjtdnpbsh]")
private let LONG_VOWEL_HINTS = ["ii", "ee", "oo", "uu", "ng"]
private let HRU_RE = compileRegex("हरु(लाई|मा|को|का|की|ले|बाट|सँग|सित|देखि|सम्म|प्रति)?$")
private let UNCHH_RE = compileRegex("उन्छ(ु|ौ|न्|िन्|स्|ौं|ौँ)?$")
private let HRU_ENDS = ["hru", "hrule", "hrulai", "hruko", "hruma", "hrubata"]
private let MYE_RE = compileRegex("^(.*(?:[ािीुू]|[गभआ]))ये(र|को|का|की|कै|न|पछि|मा|छ|थियो|)$")
private let IRAHE_RE = compileRegex("^(.*िरहे)(छ|छु|छौ|छौं|छौँ)$")
private let IRAHE_ROMAN = compileRegex("irahe(chh|x)")
private let SAK_RE = compileRegex("^सक(ेको|ेका|्यो|ियो|ेँ|्यौं|ेछ|्छ|्छु|ेन)")
private let PAR_TAIL_RE = compileRegex("(्न|ान|उन)$")
private let PARA_RE = compileRegex("^paraa?$")
private let NORM_RUN_RE = compileRegex("([a-zA-Z])\\1{2,}")
private let NORM_NON_TRAIL_RUN_RE = compileRegex("([a-zA-Z])\\1{2,}(?!\\1)[a-zA-Z]")
private let TRAIL_VV_RE = compileRegex("([aeiou])\\1$")
private let ALT_YE_RE = compileRegex("^ye(?=[a-z]{2})")
private let ALT_TE_RE = compileRegex("^te(?=[sht])")
private let ALT_IRAKHE_RE = compileRegex("irakhe")
private let ALT_AYERA_RE = compileRegex("([bcdfghjklmnpqrstvwxz])ayera$")
private let ALT_IYENA_RE = compileRegex("([bcdfghjklmnpqrstvwxz])iyena(n?)$")
private let ALT_NUBHAKO_RE = compileRegex("nubhak([oai])$")
private let ALT_EY_RE = compileRegex("([bcdfghjklmnpqrstvwxz])ey(?=$|[bcdfghjklmnpqrstvwxz])")
private let ALT_AY_AE_RE = compileRegex("([bcdfghjklmnpqrstvwxz])(?:ay|ae)$")
private let ALT_CONS_W_RE = compileRegex("([bcdfghjklmnpqrstvxz])w$")
private let ALT_VH_RE = compileRegex("vh?")
private let ALT_SIX_RE = compileRegex("6(?=[aeiou])")
private let ALT_SIX_N_RE = compileRegex("6(?=[nN])")
private let ALT_SIX_TRAIL_RE = compileRegex("([A-Za-z]{2,})6$")
private let NEPALI_6_RE = compileRegex("^(?:[A-Za-z]*6[aeiouAEIOUnN][A-Za-z'\u{2019}]*|[A-Za-z]{2,}6)$")
private let NEPALI_6_EXCL: Set<String> = ["6am", "ipv6"]
private let NEPALI_NUM_SUF_RE = compileRegex("(?i)^[1-9][0-9]*(?:tai|ta|ota|otai|wata|watai|wota|wotai|jana|janai|arba|arab|kharba|kharab|karod|crore|lakh|laakh|hajar|hajaar|khoka|rupiya|paisa|din|baje|ghanta|hapta|mahina|barsa|barsha|sal|saal|gate|gatey|ma|mai|ko|ka|ki|le|lai|bata|dekhi|samma|sanga|tira)$")
private let NEPALI_NUM_WORD_RE = compileRegex("(?i)^([1-9])(tai|ta|ota|otai|wata|watai|wota|wotai|jana|janai)$")
private let NEPALI_NUM_SPLIT_RE = compileRegex("(?i)^([1-9][0-9]*)(arba|arab|kharba|kharab|karod|crore|lakh|laakh|hajar|hajaar|khoka|rupiya|paisa|din|baje|ghanta|hapta|mahina|barsa|barsha|sal|saal|gate|gatey|ma|mai|ko|ka|ki|le|lai|bata|dekhi|samma|sanga|tira)$|^([1-9][0-9]+)(tai|ta|ota|otai|wata|watai|wota|wotai|jana|janai)$")
private let NEPALI_NUM_WORDS: [UInt8: String] = [
    UInt8(ascii: "1"): "ek",
    UInt8(ascii: "2"): "dui",
    UInt8(ascii: "3"): "tin",
    UInt8(ascii: "4"): "char",
    UInt8(ascii: "5"): "panch",
    UInt8(ascii: "6"): "chha",
    UInt8(ascii: "7"): "sat",
    UInt8(ascii: "8"): "aath",
    UInt8(ascii: "9"): "nau",
]
private let NEPALI_NUM_SPLIT_MAP: [String: String] = [
    "ta": "टा", "tai": "टै",
    "ota": "ओटा", "otai": "ओटै",
    "wata": "वटा", "watai": "वटै",
    "wota": "वटा", "wotai": "वटै",
    "jana": "जना", "janai": "जनै",
    "din": "दिन", "baje": "बजे",
    "barsa": "वर्ष", "barsha": "वर्ष",
    "ma": "मा", "mai": "मै",
    "ko": "को", "ka": "का", "ki": "की",
    "le": "ले", "lai": "लाई",
]

private func splitLeadingDigits(_ w: String) -> (String, String)? {
    var dlen = 0
    for b in w.utf8 {
        if b >= UInt8(ascii: "0") && b <= UInt8(ascii: "9") {
            dlen += 1
        } else {
            break
        }
    }
    guard dlen > 0 else { return nil }
    let idx = w.index(w.startIndex, offsetBy: dlen)
    return (String(w[..<idx]), String(w[idx...]))
}

private func isNepaliNumSuf(_ w: String) -> Bool {
    guard regexMatchesWhole(NEPALI_NUM_SUF_RE, w),
          let (_, rawSuf) = splitLeadingDigits(w) else { return false }
    if rawSuf.lowercased() == "ma" && rawSuf != "ma" && rawSuf != "MA" {
        return false
    }
    return true
}

private func splitNepaliNumSuf(_ w: String) -> (String, String)? {
    guard regexMatchesWhole(NEPALI_NUM_SPLIT_RE, w),
          let (digits, rawSuf) = splitLeadingDigits(w) else { return nil }
    let suf = rawSuf.lowercased()
    if suf == "ma" && rawSuf != "ma" && rawSuf != "MA" {
        return nil
    }
    return (digits, suf)
}
private let WORD_RE = compileRegex("^(?:[0-9]+(?=[A-Za-z])|[A-Za-z])[A-Za-z0-9_'\u{2019}]*$")
private let EN_CONTRACTION_RE = compileRegex("^(?:[a-z]+n't+|[a-z]+'(?:s+|m+|re+|ve+|ll+|d+)|y'a+ll+)$")
private let EN_CLAUSE_WORD_RE = compileRegex("^[A-Za-z][A-Za-z0-9_'\u{2019}-]*$")
internal let EN_CLAUSE_FUNC: Set<String> = [
    "a", "about", "after", "all", "also", "am", "an", "and", "another", "any", "are", "as", "at",
    "be", "because", "been", "before", "being", "between", "both", "but", "by",
    "can", "cannot", "could",
    "did", "do", "does",
    "each", "every",
    "for", "from",
    "go",
    "had", "has", "have", "he", "here", "him", "his", "how",
    "i", "if", "in", "into", "is", "it", "its",
    "just",
    "know",
    "let",
    "many", "may", "me", "might", "more", "most", "much", "must", "my",
    "no", "not", "now",
    "of", "off", "on", "only", "or", "other", "our", "out", "over",
    "please",
    "ready",
    "shall", "she", "should", "some", "such",
    "than", "thank", "thanks", "that", "the", "their", "them", "then", "there", "these", "they", "this", "those", "through", "to", "too",
    "under", "until", "up",
    "very",
    "was", "we", "well", "were", "what", "when", "where", "which", "while", "who", "why", "will", "with", "without", "would",
    "you", "your", "yours",
]
internal let EN_CLAUSE_VETO: Set<String> = [
    "ma", "ko", "ka", "ki", "le", "lai", "ta", "na", "ni", "ra", "xa", "chha", "ho", "hun",
    "thiyo", "pani", "haru", "timi", "hami", "mero", "tapai", "haina", "hola",
    "chhan", "chhaina", "xaina", "bhayo", "vayo", "hamro", "timro", "malai",
    "bata", "dekhi", "sanga", "kasto", "ramro", "garna", "garchha", "raicha",
]
private let NUM_RE = compileRegex("^\\d+(?:[.,]\\d+)*$")
private let TOKEN_RE = compileRegex(
    #"[Hh][Tt][Tt][Pp][Ss]?://\S+|[Ww][Ww][Ww]\.\S+|[\p{L}\p{M}\p{N}_.+-]+@[\p{L}\p{M}\p{N}_-]+\.[\p{L}\p{M}\p{N}_.-]+|[#@][\p{L}\p{M}\p{N}_]+|(?:[0-9]+(?=[A-Za-z])|[A-Za-z])[A-Za-z0-9_]*(?:(?:['\u2019]+|-)[A-Za-z0-9_]+)*|\d+(?:[.,]\d+)*|\s+|[\s\S]"#
)
private let HYPHEN_WORD_RE = compileRegex(#"^(?:[0-9]+(?=[A-Za-z])|[A-Za-z])[A-Za-z0-9_]*(?:(?:['\u2019]+|-)[A-Za-z0-9_]+)*$"#)
private let LEFT_TOKEN_RE = compileRegex(#"\s+|[।?!,;:]|[^\s।?!,;:]+"#)

private func isWhitespaceScalar(_ sc: UnicodeScalar) -> Bool {
    CharacterSet.whitespacesAndNewlines.contains(sc) || sc == "\u{000B}" || sc == "\u{000C}" || sc == "\u{001C}" || sc == "\u{001D}" || sc == "\u{001E}" || sc == "\u{001F}"
}

private func isWs(_ s: String) -> Bool {
    guard !s.isEmpty else { return false }
    for sc in s.unicodeScalars {
        if !isWhitespaceScalar(sc) { return false }
    }
    return true
}

private func isDeva(_ c: UnicodeScalar) -> Bool {
    c.value >= 0x0900 && c.value <= 0x097F
}

private func isDevl(_ c: UnicodeScalar) -> Bool {
    (c.value >= 0x0900 && c.value <= 0x0963) || (c.value >= 0x0971 && c.value <= 0x097F)
}

private let NE_ABBREV: Set<String> = ["डा", "प्रा", "ई", "रू", "रु", "सं", "पं", "नं", "पृ", "स्व"]

private func isNepaliAbbrev(_ run: String) -> Bool {
    guard !run.isEmpty else { return false }
    if NE_ABBREV.contains(run) { return true }
    let parts = run.split(separator: ".", omittingEmptySubsequences: false)
    guard parts.count >= 2 else { return false }
    for part in parts {
        if part.isEmpty { return false }
        for sc in part.unicodeScalars {
            if !isDevl(sc) { return false }
        }
    }
    return true
}

public func normRoman(_ w: String) -> String {
    regexReplace(NORM_RUN_RE, w, "$1")
}

private let EN_V_SUFFIXES: [String] = [
    "ive", "ice", "ve", "ves", "ved", "ving", "ver", "vers", "very", "vel", "vey",
    "ment", "tion", "sion", "ble", "ous", "ity", "ize", "ise", "vent", "view",
]
private let EN_V_PREFIXES: [String] = [
    "over", "ever", "very", "video", "visit", "value", "valid", "verify",
    "virtual", "visual", "virus", "voice", "vote",
]
private let EN_V_CLUSTERS: [String] = ["lv", "nv", "cv", "dv", "vl", "vr", "vt"]
private let EN_COMP2_SUFFIXES: [String] = [
    "tion", "sion", "ment", "ness", "able", "ible", "ical", "ious", "eous",
    "tial", "cial", "ual", "ist", "ism", "ity", "ive", "ize", "ise", "ing",
    "ous", "ful", "less", "ship", "ward",
]
private let COMP2_MIN_FREQ = 50

private func isEnglishVWord(_ w: String) -> Bool {
    let al = w.lowercased()
    if EN_V_SUFFIXES.contains(where: { al.hasSuffix($0) }) || EN_V_PREFIXES.contains(where: { al.hasPrefix($0) }) {
        return true
    }
    return EN_V_CLUSTERS.contains(where: { al.contains($0) })
}

private func isEnglishComp2(_ rl: String) -> Bool {
    EN_COMP2_SUFFIXES.contains(where: { rl.hasSuffix($0) })
}

public func normRoman2(_ w: String) -> String {
    regexReplace(NORM_RUN_RE, w, "$1$1")
}

private func hasNonTrailingRun3(_ w: String) -> Bool {
    regexContains(NORM_NON_TRAIL_RUN_RE, w)
}

public func altRoman(_ w: String) -> String {
    if regexMatchesWhole(NEPALI_NUM_WORD_RE, w), let first = w.utf8.first, let stem = NEPALI_NUM_WORDS[first] {
        let rawSuf = String(w.dropFirst()).lowercased()
        let suf: String
        switch rawSuf {
        case "wota": suf = "wata"
        case "wotai": suf = "watai"
        default: suf = rawSuf
        }
        return stem + suf
    }
    var a = w
    if NEPALI_6_EXCL.contains(a.lowercased()) { return a }
    if a.scalarContains("6")
        && a.utf8.contains(where: { ($0 >= UInt8(ascii: "a") && $0 <= UInt8(ascii: "z")) || ($0 >= UInt8(ascii: "A") && $0 <= UInt8(ascii: "Z")) }) {
        a = regexReplace(ALT_SIX_RE, a, "chh")
        a = regexReplace(ALT_SIX_N_RE, a, "chha")
        a = regexReplace(ALT_SIX_TRAIL_RE, a, "$1chha")
    }
    if a.scalarCount >= 3 && regexContains(TRAIL_VV_RE, a) {
        a = String(a.dropLast())
    }
    if a.scalarCount >= 4 {
        let s1 = regexReplace(ALT_YE_RE, a, "ya")
        let s1b = regexReplace(ALT_TE_RE, s1, "tya")
        let s2 = isEnglishVWord(s1b) ? s1b : regexReplace(ALT_VH_RE, s1b, "bh")
        a = regexReplace(ALT_IRAKHE_RE, s2, "irahe").scalarReplacing("eo", with: "yo")
        a = regexReplace(ALT_AYERA_RE, a, "$1aera")
        a = regexReplace(ALT_IYENA_RE, a, "$1iena$2")
        a = regexReplace(ALT_NUBHAKO_RE, a, "nubhaek$1")
    }
    if a.scalarCount >= 3 {
        a = regexReplace(ALT_EY_RE, a, "$1e")
        a = regexReplace(ALT_AY_AE_RE, a, "$1e")
        if a.utf8.contains(where: { $0 == UInt8(ascii: "a") || $0 == UInt8(ascii: "e") || $0 == UInt8(ascii: "i") || $0 == UInt8(ascii: "o") || $0 == UInt8(ascii: "u") }) {
            a = regexReplace(ALT_CONS_W_RE, a, "$1a")
        }
    }
    return a
}

private let FSM_CONS: Set<UnicodeScalar> = Set("कखगघङचछजझञटठडढणतथदधनपफबभमयरलवशषसहळ".unicodeScalars)
private let FSM_IV: Set<UnicodeScalar> = Set("अआइईउऊऋएऐओऔ".unicodeScalars)
private let FSM_M: Set<UnicodeScalar> = Set("ािीुूृेैोौॉ".unicodeScalars)
private let FSM_OK: [UInt8: Set<UInt8>] = [
    UInt8(ascii: "^"): Set("CV".utf8),
    UInt8(ascii: "C"): Set("CMHNXZV".utf8),
    UInt8(ascii: "V"): Set("CNXV".utf8),
    UInt8(ascii: "M"): Set("CNXV".utf8),
    UInt8(ascii: "H"): Set("CJ".utf8),
    UInt8(ascii: "J"): Set("C".utf8),
    UInt8(ascii: "N"): Set("CV".utf8),
    UInt8(ascii: "X"): Set("CV".utf8),
    UInt8(ascii: "Z"): Set("CMHN".utf8),
    UInt8(ascii: "O"): Set("CVO".utf8),
]

public func fsmOk(_ w: String) -> Bool {
    var p = UInt8(ascii: "^")
    var prevVf = 0
    for c in w.unicodeScalars {
        let k: UInt8
        if FSM_CONS.contains(c) { k = UInt8(ascii: "C") }
        else if FSM_IV.contains(c) { k = UInt8(ascii: "V") }
        else if FSM_M.contains(c) { k = UInt8(ascii: "M") }
        else if c == "्" { k = UInt8(ascii: "H") }
        else if c == "\u{200D}" { k = UInt8(ascii: "J") }
        else if c == "ं" || c == "ँ" { k = UInt8(ascii: "N") }
        else if c == "ः" { k = UInt8(ascii: "X") }
        else if c == "़" { k = UInt8(ascii: "Z") }
        else { k = UInt8(ascii: "O") }
        guard let allowed = FSM_OK[p], allowed.contains(k) else { return false }
        let vf: Int
        switch c {
        case "अ": vf = 1
        case "इ", "ई": vf = 2
        case "उ", "ऊ": vf = 3
        case "ऋ": vf = 4
        case "ए", "ऐ": vf = 5
        case "ओ", "औ", "ऑ": vf = 6
        default: vf = 0
        }
        if vf != 0 {
            if vf == prevVf { return false }
            prevVf = vf
        } else if c == "आ" {
            if prevVf == 7 { return false }
            prevVf = (prevVf == 8) ? 7 : 8
        } else if k == UInt8(ascii: "N") {
            if prevVf == 8 { prevVf = 7 }
        } else {
            prevVf = 0
        }
        p = k
    }
    return p != UInt8(ascii: "^")
}

/// Pure-Swift hybrid Romanized Nepali transliteration engine (1:1 port of `HybridEngine` in `TlmEngine.kt`).
public final class HybridEngine {
    private let neural: TlmNeuralProtocol
    public let lexicon: TlmLexiconProtocol
    private let direct: [String: [String]]
    private let baseKeep: Set<String>
    private let chatKeepWords: Set<String>
    private let combinedKeep: Set<String>
    private var activeKeep: Set<String>
    private let suffixes: [(String, String)]
    private let join: Set<String>
    private let p: TlmParams
    private let ctx: TlmCtxScorerProtocol?

    /// When enabled, Nepanglish chat slang tokens (`keep_tiers.chat`) stay in Latin by default.
    public var chatKeepEnabled: Bool {
        didSet {
            if oldValue == chatKeepEnabled { return }
            activeKeep = chatKeepEnabled ? combinedKeep : baseKeep
            cache.removeAll()
        }
    }

    public var definitive: Set<String> = []
    public var modelFingerprint: UInt64 = 0
    public var freqTab: TlmFreqTab?
    public var prefixes: TlmPrefixTable?
    public var ctxTable: Ctx1Table?
    public var bigramSource: BigramScoreSource?

    private let suffixRomanSet: Set<String>
    private let nwpLock = NSLock()
    private var nextWordPredictor: NextWordPredictor?
    private let glideLock = NSLock()
    private var glideIndex: SpatialQwerty.GlideIndex?

    private let cache = LRUCache<String, TlmRanked>(capacity: 4000)

    private let whoNext: Set<String> = ["हो", "हुन्", "हुनुहुन्छ", "होइन", "छ", "छन्", "हुन्छ"]
    private let pronoun: Set<String> = ["तपाईं", "तिमी", "ऊ", "यो", "त्यो", "उनी", "को"]
    private let subj1p: Set<String> = ["हामी", "हामीले"]
    private let subj1s: Set<String> = ["म", "मैले"]
    private let subj2: Set<String> = ["तिमी", "तिमीले"]
    private let reset: Set<String> = ["ऊ", "उनी", "उसले", "उनले", "यसले", "त्यसले", "तिनीहरू", "उनीहरू", "यो", "त्यो", "तपाईं", "तपाईंले"]
    private let verbish: [String] = ["छु", "छ", "छौं", "छौँ", "छौ", "छन्", "यो", "एँ", "ए", "ये", "यौ", "यौं", "यौँ", "एको", "थियो", "हुन्छ", "ेर", "दै", "ने", "ला", "ली", "इन्", "इयो", "ेँ", "होस्", "नुस्", "नुभयो", "नुहुन्छ", "काले", "एपछि", "सकेपछि"]
    private let particles: Set<String> = ["र", "तर", "कि", "अनि", "भने", "जब", "अब", "त", "नि", "पनि", "के", "कसरी", "किन", "भोलि", "आज", "हिजो", "अहिले", "फेरि", "चाहिँ", "बिना", "लागि", "त्यसैले", "किनभने", "किनकि", "जसले", "तैपनि", "अर्थात्", "पछि", "अगाडि", "अघि", "गर्दा", "हुँदा", "भनेर"]
    private let maNext: Set<String> = ["लाई", "ले", "को", "का", "बाट", "भन्दा", "सँग", "सित", "देखि", "सम्म", "प्रति"]
    private let maJoinExempt: Set<String> = ["हरू", "हरु", "सम्म"]
    private let maCaseSuffix: [String] = ["लाई", "बाट", "देखि"]
    private let khanNext: Set<String> = ["man", "jana", "jane", "gaye", "gayo", "gayau", "gaya", "janxu", "jaanxu", "janchu", "janchhu", "jaanchhu", "jaanchu", "janxa", "janchha", "jaanchha", "gayeko"]
    private let sangaiNot: [String] = ["मा", "देखि", "बाट", "सम्म", "लाई", "भन्दा", "एर"]
    private let pratiNot: Set<String> = ["एक", "दुई", "तीन", "चार", "पाँच", "छ", "सात", "आठ", "नौ", "दस", "अन्तिम", "डिजिटल", "नयाँ", "अर्को", "पहिलो", "सक्कल", "छाया"]
    private let bhandaNot: Set<String> = ["राम्ररी", "भनेर", "गरेर"]
    private let maJoinNot: [String] = ["ले", "लाई", "बाट", "देखि", "सम्म", "होस्", "नुस्", "पछि"]
    private let maPunct: Set<String> = ["।", "?", "!", ",", ";", "\"", "'", "“", "‘", "(", ":", "-", "—"]
    private let poss: Set<String> = ["मेरो", "तिम्रो", "हाम्रो", "उसको", "यसको", "उनको", "तपाईंको", "तिनको", "उहाँको"]
    private let notSubjNext: Set<String> = ["लाई", "को", "का", "की", "सँग", "बाट", "देखि", "भन्दा", "सित", "प्रति"]
    private let clauseBreakPunct: Set<String> = ["।", "?", "!", ",", ";", "\"", "'", "“", "”", "‘", "’", "(", ")", ":", "-", "—"]
    private let kiFemNext: Set<String> = [
        "आमा", "दिदी", "बहिनी", "छोरी", "श्रीमती", "पत्नी", "बुहारी", "भाउजू", "भाउजु", "काकी", "माइजू", "माइजु",
        "फुपू", "फुपु", "सानीमा", "ठूलीआमा", "ठुलीआमा", "हजुरआमा", "बजै", "नातिनी", "भतिजी", "भान्जी", "साली",
        "सासू", "सासु", "नन्द", "आमाजू", "आमाजु", "प्रेमिका", "केटी", "महिला", "नारी", "स्त्री", "युवती", "बालिका",
        "रानी", "राजकुमारी", "देवी", "अभिनेत्री", "गायिका", "लेखिका", "शिक्षिका", "नेत्री", "नायिका", "छात्रा",
        "राम्री", "नराम्री", "सुन्दरी", "प्यारी", "सानी", "ठूली", "ठुली", "काली", "गोरी", "अग्ली", "होची", "मोटी",
        "पातली", "बुढी", "बूढी", "दुलही", "बेहुली", "कुमारी", "गर्भवती", "जेठी", "माइली", "माहिली", "साइली", "साहिली",
        "काइली", "काहिली", "कान्छी", "एक्ली", "बाठी", "लाटी",
        "थिइन्", "थिई", "थिईन्", "छिन्", "हुन्", "रहिछन्", "रहिछिन्", "भइन्", "भई", "भईन्", "भएकी", "गएकी", "आएकी",
        "बसेकी", "पढेकी", "लेखेकी", "देखेकी", "सुनेकी", "गरेकी", "लिएकी", "दिएकी", "बनेकी", "जन्मेकी", "जन्मिएकी",
        "हुर्केकी", "हुर्किएकी", "परेकी", "सकेकी", "पाएकी", "रहेकी",
    ]
    private let kiVerb: [String] = ["यो", "छ", "छन्", "हो", "भो", "थियो", "छु", "छौ", "छौं", "छौँ", "एँ", "ला", "हुन्छ", "यौ", "यौं", "यौँ", "छिन्", "ेँ", "ने", "छस्", "नस्", "एस्", "इस्", "नुस्", "ओस्", "ोस्"]
    private let par: Set<String> = ["पर्छ", "पर्दैन", "पर्‍यो", "पर्यो", "पर्ने", "पर्नेछ"]
    private let hon: Set<String> = ["हुन्छ", "भयो", "भएको", "हुनुभयो", "हुनुहोस्", "हुनुहुन्छ", "भएन", "हुनेछ", "हुँदैन", "हुनुहुन्न", "पर्छ", "पर्दैन", "पर्‍यो", "पर्ने", "पर्नेछ"]
    private let punct: Set<String> = ["।", "?", "!", ",", ";"]
    private let lockWords: Set<String> = ["ma", "k", "baba", "paani", "sir"]
    private let ctxPunct: Set<String> = [",", ";", ":", "।", "?", "!"]

    private let PANI_PREV: Set<String> = ["यहाँ", "त्यहाँ", "कहाँ", "धारामा", "तातो", "चिसो", "सफा", "फोहोर"]
    private let PANI_NEXT: Set<String> = ["छ", "छैन", "थियो", "थिएन", "पर्यो", "पर्‍यो", "पर्छ"]
    private let PANI_PREV2: Set<String> = ["आज", "भोलि", "हिजो", "अहिले", "त", "धेरै", "बिहानै"]
    private let PANI_NEXT2: Set<String> = ["परेन", "पर्दैन", "परिरहेको", "पर्दै"]

    public init(
        neural: TlmNeuralProtocol,
        lexicon: TlmLexiconProtocol,
        direct: [String: [String]],
        keep: Set<String>,
        suffixes: [(String, String)],
        join: Set<String>,
        params: TlmParams = TlmParams(),
        ctx: TlmCtxScorerProtocol? = nil,
        keepTiers: [String: Set<String>] = [:],
        chatKeepEnabled: Bool = true
    ) {
        self.neural = neural
        self.lexicon = lexicon
        self.direct = direct
        self.baseKeep = keep
        let chatWords = keepTiers["chat"] ?? []
        self.chatKeepWords = chatWords
        self.combinedKeep = chatWords.isEmpty ? keep : keep.union(chatWords)
        self.chatKeepEnabled = chatKeepEnabled
        self.activeKeep = chatKeepEnabled ? self.combinedKeep : self.baseKeep
        self.suffixes = suffixes
        self.suffixRomanSet = Set(suffixes.map { $0.0 })
        self.join = join
        self.p = params
        self.ctx = ctx
    }

    // MARK: - Layer 1

    private func asciiLower(_ s: String) -> String {
        var out = ""
        out.reserveCapacity(s.utf8.count)
        for b in s.lowercased().utf8 where b >= UInt8(ascii: "a") && b <= UInt8(ascii: "z") {
            out.append(Character(UnicodeScalar(b)))
        }
        return out
    }

    private func asciiLowerAlnum(_ s: String) -> String {
        var out = ""
        out.reserveCapacity(s.utf8.count)
        for b in s.lowercased().utf8 where (b >= UInt8(ascii: "a") && b <= UInt8(ascii: "z")) || (b >= UInt8(ascii: "0") && b <= UInt8(ascii: "9")) {
            out.append(Character(UnicodeScalar(b)))
        }
        return out
    }

    internal func keepStemSplit(_ roman: String) -> (String, String)? {
        let rl = asciiLowerAlnum(roman)
        if rl.scalarCount < 5 || direct[rl] != nil { return nil }
        if let topLex = lexicon.fullWords(for: TlmKeys.rkey(rl), limit: 1).first,
           (lexicon.frequency(of: topLex) ?? 0) >= 500 {
            return nil
        }
        var bestSr = ""
        var bestStem = ""
        var bestSd = ""
        for (sr, sd) in suffixes {
            if rl.scalarEnds(with: sr) && rl.scalarCount - sr.scalarCount >= 3 {
                let stemR = rl.dropLastScalars(sr.scalarCount)
                if activeKeep.contains(stemR) && (chatKeepEnabled || direct[stemR] == nil) && sr.scalarCount > bestSr.scalarCount {
                    bestSr = sr
                    bestStem = stemR
                    bestSd = sd
                }
            }
        }
        return bestSr.isEmpty ? nil : (bestStem, bestSd)
    }

    internal func lexCands(_ roman: String) -> OrderedMap<String, (String, Int)> {
        var out = OrderedMap<String, (String, Int)>()
        let k = TlmKeys.rkey(roman)
        let rl = asciiLower(roman)
        var keys: [String] = [k]
        if rl.scalarContains("gy") && k.scalarContains("J") {
            keys.append(k.scalarReplacing("J", with: "gy"))
        }
        if rl.scalarEnds(with: "oo") && !rl.scalarEnds(with: "ooo") && k.scalarEnds(with: "u") {
            for x in keys where x.scalarEnds(with: "u") {
                keys.append(x.dropLastScalars(1) + "o")
            }
        }
        if rl.scalarCount >= 4 && rl.scalarEnds(with: "am") {
            let ka = TlmKeys.rkey(rl.dropLastScalars(2) + "aun")
            if !ka.isEmpty && !keys.contains(ka) {
                keys.append(ka)
            }
            if ka.scalarEnds(with: "n") && ka.scalarCount > 1 {
                let kn = ka.dropLastScalars(1)
                if !keys.contains(kn) {
                    keys.append(kn)
                }
            }
        }
        if rl.scalarCount >= 4 && rl.scalarEnds(with: "em") {
            for altK in [TlmKeys.rkey(rl.dropLastScalars(2) + "yaun"), TlmKeys.rkey(rl.dropLastScalars(2) + "en")] {
                if !altK.isEmpty && !keys.contains(altK) {
                    keys.append(altK)
                }
            }
        }
        for kk in keys {
            for w in lexicon.fullWords(for: kk, limit: p.nFull) where !out.contains(w) {
                out[w] = ("lex", lexicon.frequency(of: w) ?? 0)
            }
            for w in lexicon.nnWords(for: TlmKeys.nokey(kk), limit: p.nNn) where !out.contains(w) {
                out[w] = ("lex_nn", lexicon.frequency(of: w) ?? 0)
            }
        }
        let topLexFreq: Int = {
            if let topLex = lexicon.fullWords(for: k, limit: 1).first {
                return lexicon.frequency(of: topLex) ?? 0
            }
            return 0
        }()
        if rl.scalarCount >= 5 && rl.scalarEnds(with: "nus") {
            let nk = TlmKeys.rkey(rl.dropLastScalars(3) + "nuhos")
            if !nk.isEmpty {
                var nhHits = lexicon.fullWords(for: nk, limit: p.nFull)
                for w in lexicon.nnWords(for: TlmKeys.nokey(nk), limit: p.nNn) where !nhHits.contains(w) {
                    nhHits.append(w)
                }
                let nuhosScalars = "नुहोस्".unicodeScalars.count
                for w in nhHits where w.scalarEnds(with: "नुहोस्") {
                    let cw = w.dropLastScalars(nuhosScalars) + "नुस्"
                    if !out.contains(cw) {
                        let sf = lexicon.frequency(of: w) ?? 0
                        out[cw] = ("lex", max(lexicon.frequency(of: cw) ?? 0, sf))
                    }
                }
            }
        }
        for (sr, sd) in suffixes {
            if rl.scalarEnds(with: sr) && rl.scalarCount - sr.scalarCount >= 2 {
                let stemR = rl.dropLastScalars(sr.scalarCount)
                let sk = TlmKeys.rkey(stemR)
                if sk.isEmpty { continue }
                let dirStems = direct[stemR] ?? []
                var stems: [String] = []
                for w in dirStems where !stems.contains(w) {
                    stems.append(w)
                }
                for w in lexicon.fullWords(for: sk, limit: p.nStem) where !stems.contains(w) {
                    stems.append(w)
                }
                for w in lexicon.nnWords(for: TlmKeys.nokey(sk), limit: 2) where !stems.contains(w) {
                    stems.append(w)
                }
                let srk = TlmKeys.rkey(sr)
                let promoteDirect = !dirStems.isEmpty && stemR.scalarCount >= 3 && direct[rl] == nil && topLexFreq < 100
                for st in stems {
                    if join.contains(st) { continue }
                    if (sd.scalarStarts(with: "हरू") && (st.scalarEnds(with: "हरू") || st.scalarEnds(with: "हरु"))) ||
                        (st.scalarEnds(with: sd) && (srk.isEmpty || !sk.scalarEnds(with: srk))) {
                        continue
                    }
                    let w = st + sd
                    if promoteDirect, let dirIdx = dirStems.firstIndex(of: st) {
                        if let existing = out[w] {
                            if existing.0 != "direct" {
                                out[w] = ("direct", dirIdx)
                            }
                        } else {
                            out[w] = ("direct", dirIdx)
                        }
                    } else if !out.contains(w) {
                        let sf = lexicon.frequency(of: st) ?? 500
                        let eff = lexicon.frequency(of: w).map { max($0, sf) } ?? sf
                        out[w] = ("comp", eff)
                    }
                }
            }
        }
        if let ks = keepStemSplit(roman) {
            out[ks.0 + ks.1] = ("keep_comp", 0)
        }
        return out
    }

    internal func comp2Cands(_ roman: String) -> OrderedMap<String, (String, Int)> {
        let rl = asciiLower(roman)
        var out = OrderedMap<String, (String, Int)>()
        let len = rl.scalarCount
        if len < 9 || isEnglishComp2(rl) { return out }
        for i in 3..<(len - 2) {
            let left = rl.scalarSubstring(0, i)
            let right = rl.scalarSubstring(from: i)
            let xs = lexicon.fullWords(for: TlmKeys.rkey(left), limit: 2)
            let ys = lexicon.fullWords(for: TlmKeys.rkey(right), limit: 2)
            for x in xs where x.scalarCount >= 2 {
                for y in ys where y.scalarCount >= 2 {
                    let mf = min(lexicon.frequency(of: x) ?? 0, lexicon.frequency(of: y) ?? 0)
                    let xy = x + y
                    if mf >= COMP2_MIN_FREQ && !out.contains(xy) && fsmOk(xy) {
                        out[xy] = ("comp2", mf)
                    }
                }
            }
        }
        return out
    }

    internal func canon(_ n0: String, _ kind: String, _ w: String = "", _ lp: Double = -99.0) -> String {
        if kind == "keep_comp" || kind == "direct" { return n0 }
        if n0 == "गरो" { return "गाह्रो" }
        let ns0 = n0 as NSString
        if let mr = IRAHE_RE.firstMatch(in: n0, options: [], range: NSRange(location: 0, length: ns0.length)),
           regexContains(IRAHE_ROMAN, w) {
            return ns0.substring(with: mr.range(at: 1)) + "को " + ns0.substring(with: mr.range(at: 2))
        }
        let wl = w.lowercased()
        if wl == "sorry" && n0 == "सोरी" { return "सरी" }
        var n = n0.scalarContains("उन्छ") ? regexReplace(UNCHH_RE, n0, "उँछ$1") : n0
        if n.scalarStarts(with: "तपाईँ") { return "तपाईं" + n.scalarSubstring(from: 5) }
        if n.scalarStarts(with: "तपाई") && !n.scalarStarts(with: "तपाईं") && !n.scalarStarts(with: "तपाईँ") {
            return "तपाईं" + n.scalarSubstring(from: 4)
        }
        let nsn = n as NSString
        if let mye = MYE_RE.firstMatch(in: n, options: [], range: NSRange(location: 0, length: nsn.length)) {
            let alt = nsn.substring(with: mye.range(at: 1)) + "ए" + nsn.substring(with: mye.range(at: 2))
            if (lexicon.frequency(of: alt) ?? 0) >= (lexicon.frequency(of: n) ?? 0) {
                n = alt
            }
        }
        if n.scalarEnds(with: "द्") {
            let trimmed = n.dropLastScalars(1)
            let tf = lexicon.frequency(of: trimmed) ?? 0
            if tf >= 2 * (lexicon.frequency(of: n) ?? 0) && tf >= 200 {
                n = trimmed
            }
        }
        if HRU_ENDS.contains(where: { wl.scalarEnds(with: $0) }) && n.scalarCount >= 5 && n.scalarContains("हरु") {
            n = regexReplace(HRU_RE, n, "हरू$1")
        }
        if (LONG_VOWEL_HINTS.contains(where: { wl.scalarContains($0) }) || regexContains(NASAL_CLUSTER_RE, wl)) && lp > -1.8 {
            return n
        }
        if wl.scalarContains("sh") && (n.scalarContains("श") || n.scalarContains("ष")) && lp > -1.2 {
            return n
        }
        if let alt = lexicon.snapWord(for: TlmKeys.hdkey(n)), alt != n,
           let af = lexicon.frequency(of: alt), af >= p.snapMin,
           Double(lexicon.frequency(of: n) ?? 0) < p.snapRatio * Double(af) {
            return alt
        }
        return n
    }

    private func b(_ f: Int) -> Double {
        if f >= p.fmin {
            return p.lam * log1p(Double(f)) + p.mu - (f <= p.genMax ? p.genPen : 0.0)
        }
        return p.oov
    }

    private func gate(_ n: String, _ kind: String, _ lp: Double, _ mx: Double, _ bk: String?, _ rkW: String?, _ hasStrongLex: Bool) -> Double {
        var g = 0.0
        if p.gateK != 0.0 && (kind == "lex" || kind == "lex_nn" || kind == "comp" || kind == "comp2") {
            g = p.gateK * max(0.0, (mx - lp) - p.gateD)
            if let bk = bk, TlmKeys.hdkey(n) == bk { g *= p.gateHm }
        }
        if kind == "beam", let rkW = rkW, lexicon.frequency(of: n) != nil,
           !(hasStrongLex && TlmKeys.dkey(n) != rkW), TlmKeys.dkey(n) != rkW {
            g += 1.2 * max(0.0, (mx - lp) - 2.4)
        }
        return g
    }

    private func shield(_ n: String, _ kind: String, _ f: Int, _ pr: Double, _ lp: Double, _ mx: Double, _ sent: Bool) -> Double {
        if !sent || p.shTau.isNaN || kind == "direct" || pr <= 0.0 || (mx - lp) <= p.shTau { return pr }
        let inLex = lexicon.frequency(of: n) != nil
        let lock = p.shLock.isNaN ? 15.0 : p.shLock
        if (!inLex && (kind == "comp" || kind == "comp2")) ||
            (f < 15 && (mx - lp) > max(p.shTau, 2.2) && !(inLex && Double(lexicon.frequency(of: n) ?? 0) >= lock)) {
            return pr * p.shAtt
        }
        return pr
    }

    private func prior(_ w: String, _ kind: String, _ f: Int, _ lp: Double, _ rkW: String?, _ hasStrongLex: Bool) -> Double {
        switch kind {
        case "beam":
            if let wf = lexicon.frequency(of: w), !(hasStrongLex && rkW != nil && TlmKeys.dkey(w) != rkW!) {
                return b(wf)
            }
            return p.oov + (lp >= p.confLp ? p.oovConf : 0.0)
        case "direct":
            return p.direct - p.directStep * Double(f) + (lp < p.dfloor ? p.dfloor - lp : 0.0)
        case "comp2":
            return b(f) - p.comp2Pen
        case "lex":
            return b(f)
        case "lex_nn":
            return b(f) - p.nnPen
        case "comp":
            return lexicon.frequency(of: w).map { b($0) } ?? (b(f) - p.compPen)
        case "keep_comp":
            return p.direct
        default:
            return 0.0
        }
    }

    private final class PoolEntry {
        var kind: String
        var f: Int
        var lp: Double?
        init(kind: String, f: Int, lp: Double?) {
            self.kind = kind
            self.f = f
            self.lp = lp
        }
    }

    private func cacheKey(lang: String, sent: Bool, w: String) -> String {
        "\(lang)|\(sent ? 1 : 0)|\(w)"
    }

    public func rankWord(_ roman: String, topn: Int = 5, lang: String = "ne", sent: Bool = false, deep: Bool = true) throws -> TlmRanked {
        let rl = roman.lowercased()
        let w1 = normRoman(rl)
        let w2 = normRoman2(rl)
        var w = w1
        var elongAlt: String? = nil
        if w2 != w1 && lang == "ne" {
            if (direct[w2] != nil && direct[w1] == nil) || (direct[w1] == nil && hasNonTrailingRun3(rl)) {
                w = w2
                elongAlt = w1
            } else {
                w = w1
                elongAlt = w2
            }
        }
        if lang == "ne", let (digits, suf) = splitNepaliNumSuf(w) {
            let devaDigits: [Character] = ["०", "१", "२", "३", "४", "५", "६", "७", "८", "९"]
            var prefix = ""
            for sc in digits.unicodeScalars {
                if sc.value >= 0x30 && sc.value <= 0x39 {
                    prefix.append(devaDigits[Int(sc.value - 0x30)])
                } else {
                    prefix.append(Character(sc))
                }
            }
            if let mapped = NEPALI_NUM_SPLIT_MAP[suf] {
                return [TlmRankedEntry(word: prefix + mapped, score: 0.0, kind: "direct")]
            }
            let sub = try rankWord(suf, topn: topn, lang: lang, sent: sent, deep: deep)
            return sub.map { TlmRankedEntry(word: prefix + $0.word, score: $0.score, kind: $0.kind) }
        }
        if lang == "ne" && regexMatchesWhole(NEPALI_NUM_WORD_RE, w) && direct[w] == nil {
            return try rankWord(altRoman(w), topn: topn, lang: lang, sent: sent, deep: deep)
        }
        if lang == "ne" && regexMatchesWhole(NEPALI_6_RE, w) && !NEPALI_6_EXCL.contains(w) && direct[w] == nil {
            let a = altRoman(w)
            if a != w {
                return try rankWord(a, topn: topn, lang: lang, sent: sent, deep: deep)
            }
        }
        let baseCk = cacheKey(lang: lang, sent: sent, w: w)
        let ck = (elongAlt != nil ? "\(baseCk)|\(elongAlt!)" : baseCk) + "|s"
        if let hit = cache.get(ck) {
            return Array(hit.prefix(topn))
        }
        let precomputed: TlmRanked? = (lang == "ne" && elongAlt == nil && keepStemSplit(w) == nil) ? prefixes?.lookup(key: w, sent: sent) : nil
        let res: TlmRanked
        if let pre = precomputed {
            res = pre
        } else {
            res = try rank(w: w, lang: lang, sent: sent, nn: neural, elongAlt: elongAlt)
        }
        cache.set(ck, value: res)
        return Array(res.prefix(topn))
    }

    private func rank(w: String, lang: String, sent: Bool, nn: TlmNeuralProtocol, elongAlt: String? = nil) throws -> TlmRanked {
        let e = try nn.encode(word: w, lang: lang)
        var pool = OrderedMap<String, PoolEntry>()
        if lang == "ne" {
            for (n, kf) in lexCands(w) {
                pool[n] = PoolEntry(kind: kf.0, f: kf.1, lp: kf.0 == "keep_comp" ? 0.0 : nil)
            }
            if let dirs = direct[w] {
                for (pos, n) in dirs.enumerated() {
                    if let x = pool[n] {
                        x.kind = "direct"
                        x.f = pos
                    } else {
                        pool[n] = PoolEntry(kind: "direct", f: pos, lp: nil)
                    }
                }
            }
            let names = pool.keys.filter { pool[$0]!.lp == nil }
            if !names.isEmpty {
                let scores = try nn.score(enc: e, cands: names)
                for (i, s) in scores.enumerated() {
                    pool[names[i]]!.lp = Double(s)
                }
            }
        }

        var altViews: [String] = []
        if lang == "ne" {
            if let eaW = elongAlt, eaW != w {
                altViews.append(eaW)
            }
            let a = altRoman(w)
            let isDirectTrailVv = direct[w] != nil && w.scalarCount >= 3 && regexContains(TRAIL_VV_RE, w) && a == String(w.dropLast())
            if a != w && !isDirectTrailVv && !altViews.contains(a) {
                altViews.append(a)
            }
        }
        var activeAlts: [(String, Any)] = []
        if !altViews.isEmpty {
            for av in altViews {
                for (n, kf) in lexCands(av) where !pool.contains(n) {
                    pool[n] = PoolEntry(kind: kf.0, f: kf.1, lp: kf.0 == "keep_comp" ? 0.0 : nil)
                }
                if let dirs = direct[av] {
                    for (pos, n) in dirs.enumerated() where !pool.contains(n) {
                        pool[n] = PoolEntry(kind: "direct", f: pos, lp: nil)
                    }
                }
            }
            let nul = pool.keys.filter { pool[$0]!.lp == nil }
            if !nul.isEmpty {
                let scores = try nn.score(enc: e, cands: nul)
                for (i, s) in scores.enumerated() {
                    pool[nul[i]]!.lp = Double(s)
                }
            }
            var mxAlt = -1e9
            for v in pool.values {
                mxAlt = max(mxAlt, v.lp ?? -1e9)
            }
            for av in altViews {
                if pool.isEmpty || mxAlt < -p.altPen || direct[av] != nil {
                    let ea = try nn.encode(word: av, lang: lang)
                    activeAlts.append((av, ea))
                    let all = pool.keys.filter { pool[$0]!.kind != "keep_comp" }
                    if !all.isEmpty {
                        let scores = try nn.score(enc: ea, cands: all)
                        for (i, s) in scores.enumerated() {
                            let v = pool[all[i]]!
                            v.lp = max(v.lp ?? -1e9, Double(s) - p.altPen)
                        }
                    }
                }
            }
        }

        var mx = -1e9
        for v in pool.values {
            mx = max(mx, v.lp ?? -1e9)
        }
        let thr = (sent && !p.shBeam.isNaN) ? max(p.beamThr, p.shBeam) : p.beamThr
        let forceBeam = lang != "ne" || pool.isEmpty
        let needMinPool = !sent && pool.count < 3
        let needsBeam = forceBeam || needMinPool || mx < thr
        if needsBeam {
            if lang == "ne" {
                var c2Names: [String] = []
                for (n, kf) in comp2Cands(w) where !pool.contains(n) {
                    pool[n] = PoolEntry(kind: kf.0, f: kf.1, lp: nil)
                    c2Names.append(n)
                }
                if !c2Names.isEmpty {
                    let scores = try nn.score(enc: e, cands: c2Names)
                    for (i, s) in scores.enumerated() {
                        pool[c2Names[i]]!.lp = Double(s)
                    }
                }
            }
            var addW: [String] = []
            for (n, lp) in try nn.beam(enc: e, k: p.k) {
                if let x = pool[n] {
                    x.lp = (!activeAlts.isEmpty) ? max(x.lp ?? -1e9, Double(lp)) : Double(lp)
                } else if fsmOk(n) {
                    pool[n] = PoolEntry(kind: "beam", f: 0, lp: Double(lp))
                    addW.append(n)
                }
            }
            for (_, ea) in activeAlts {
                var addA: [String] = []
                for (n, lp) in try nn.beam(enc: ea, k: p.k) {
                    if let x = pool[n] {
                        x.lp = max(x.lp ?? -1e9, Double(lp) - p.altPen)
                    } else if fsmOk(n) {
                        pool[n] = PoolEntry(kind: "beam", f: 0, lp: Double(lp) - p.altPen)
                        addA.append(n)
                    }
                }
                if !addA.isEmpty {
                    let scores = try nn.score(enc: e, cands: addA)
                    for (i, s) in scores.enumerated() {
                        let v = pool[addA[i]]!
                        v.lp = max(v.lp ?? -1e9, Double(s))
                    }
                }
                if !addW.isEmpty {
                    let scores = try nn.score(enc: ea, cands: addW)
                    for (i, s) in scores.enumerated() {
                        let v = pool[addW[i]]!
                        v.lp = max(v.lp ?? -1e9, Double(s) - p.altPen)
                    }
                }
            }
        }

        if lang == "ne" {
            let otherThr = (!sent && !p.shBeam.isNaN) ? max(p.beamThr, p.shBeam) : p.beamThr
            let otherNeedMinPool = sent && pool.count < 3
            if needsBeam == (forceBeam || otherNeedMinPool || mx < otherThr) {
                cache.set(cacheKey(lang: lang, sent: !sent, w: w) + "|s", value: rankPool(w: w, lang: lang, sent: !sent, pool: pool))
            }
        }
        return rankPool(w: w, lang: lang, sent: sent, pool: pool)
    }

    private func rankPool(w: String, lang: String, sent: Bool, pool: OrderedMap<String, PoolEntry>) -> TlmRanked {
        var best = OrderedMap<String, (Double, String)>()
        var gmx = -1e9
        var gbn: String? = nil
        var hasStrongLex = false
        var hasShortNasal = false
        var isChhu = false
        for (n, x) in pool {
            let l = x.lp ?? -1e9
            if l > gmx {
                gmx = l
                gbn = n
            }
            if lang == "ne" && x.kind == "lex" && x.f >= 500 && l >= -1.8 { hasStrongLex = true }
            if lang == "ne" && x.kind == "lex" && x.f >= 50 && !n.scalarContains("ाँ") &&
                (n.scalarContains("ं") || n.scalarContains("ण्ड") || n.scalarContains("न्द")) {
                hasShortNasal = true
            }
            if lang == "ne" && (n.scalarEnds(with: "छु") || n.scalarEnds(with: "उन्छु")) { isChhu = true }
        }
        let ft: TlmFreqTab? = (lang == "ne") ? freqTab : nil
        hasShortNasal = hasShortNasal && !w.scalarContains("aa") && regexContains(NASAL_RE, w)
        isChhu = isChhu && (w.scalarEnds(with: "chhu") || w.scalarEnds(with: "xu"))
        let gbk = gbn.map { TlmKeys.hdkey($0) }
        let rkW = lang == "ne" ? TlmKeys.rkey(w) : nil
        gmx = max(gmx, -25.0)

        for (n, x) in pool {
            let l = x.lp ?? -1e9
            let m = lang == "ne" ? canon(n, x.kind, w, l) : n
            let fEff = (lang == "ne" && w == "pani" && n == "पानी" && x.kind == "direct" && x.f == 0) ? 1 : x.f
            var sc: Double
            if let ft = ft, x.kind != "direct" && x.kind != "keep_comp" {
                let lf = ft.logf(n)
                let ftTerm: Double
                if !lf.isNaN {
                    ftTerm = p.ftLam * lf
                } else if x.kind == "comp" && x.f >= p.ftCmin {
                    ftTerm = p.ftCmp
                } else {
                    ftTerm = p.ftUnk
                }
                let lexBonus = (lexicon.frequency(of: n) != nil) ? p.ftLex : 0.0
                sc = l + p.ftOff + ftTerm + lexBonus - p.ftGate * max(0.0, gmx - l - p.ftGap)
            } else {
                // inside a sentence a curated entry leaves room for the context scorer
                let pr = prior(n, x.kind, fEff, l, rkW, hasStrongLex) + ((sent && x.kind == "direct") ? (p.directSent - p.direct) : 0.0)
                sc = l + (lang == "ne" ? shield(n, x.kind, fEff, pr, l, gmx, sent) : pr) - (lang == "ne" ? gate(n, x.kind, l, gmx, gbk, rkW, hasStrongLex) : 0.0)
            }
            if lang == "ne" {
                if hasShortNasal && n.scalarContains("ाँ") { sc -= 1.2 }
                if isChhu {
                    if m.scalarEnds(with: "छु") { sc += 3.0 }
                    else if m.scalarEnds(with: "ला") { sc -= 8.0 }
                }
                if x.kind != "direct", let gbn = gbn, n != gbn,
                   w.scalarContains("b") && !w.scalarContains("v") && !w.scalarContains("w"),
                   gbn.dropFirstScalars(1).scalarContains("ब") && !gbn.dropFirstScalars(1).scalarContains("व"),
                   n.dropFirstScalars(1).scalarContains("व") && !n.dropFirstScalars(1).scalarContains("ब"),
                   gmx > -0.65 && (gmx - l) > 1.2 && x.f < 100 {
                    sc -= 2.0 * (gmx - l)
                }
            }
            if let cur = best[m] {
                if sc > cur.0 { best[m] = (sc, x.kind) }
            } else {
                best[m] = (sc, x.kind)
            }
            if m != n {
                if let curN = best[n] {
                    if sc - 0.15 > curN.0 { best[n] = (sc - 0.15, x.kind) }
                } else {
                    best[n] = (sc - 0.15, x.kind)
                }
            }
        }
        if lang == "ne" && !sent && !best.isEmpty {
            var tw: String? = nil
            var ts = -1e9
            for (k, v) in best where v.0 > ts {
                ts = v.0
                tw = k
            }
            if let tw = tw, tw.scalarContains("\u{0901}") {
                let altNas = tw.scalarReplacing("\u{0901}", with: "\u{0902}")
                if !best.contains(altNas) {
                    best[altNas] = (ts - 0.85, "alt")
                }
            }
        }
        let entries = best.map { TlmRankedEntry(word: $0.0, score: $0.1.0, kind: $0.1.1) }
        let sorted = entries.sorted { $0.score > $1.score }
        return Array(sorted.prefix(12))
    }

    public func candidates(_ word: String, n: Int = 5, lang: String = "ne") throws -> [String] {
        try rankWord(word, topn: n, lang: lang).map { $0.word }
    }

    private func normalizeKeepKey(_ s: String) -> String {
        let replaced = s.replacingOccurrences(of: "\u{2019}", with: "'").lowercased()
        var end = replaced.unicodeScalars.endIndex
        let start = replaced.unicodeScalars.startIndex
        while end > start {
            let prev = replaced.unicodeScalars.index(before: end)
            if replaced.unicodeScalars[prev] == "'" {
                end = prev
            } else {
                break
            }
        }
        return String(replaced.unicodeScalars[start..<end])
    }

    private func isWord(_ t: String) -> Bool {
        if !regexMatchesWhole(WORD_RE, t) { return false }
        if keepsLatin(t) { return false }
        let hasDigit = t.unicodeScalars.contains { $0.value >= 0x30 && $0.value <= 0x39 }
        if hasDigit && !((regexMatchesWhole(NEPALI_6_RE, t) && !NEPALI_6_EXCL.contains(t.lowercased())) || isNepaliNumSuf(t) || keepStemSplit(t) != nil) { return false }
        return true
    }

    private func expandTokens(_ toks: [String]) -> [String] {
        var out: [String] = []
        out.reserveCapacity(toks.count)
        for t in toks {
            if t.contains("-") && regexMatchesWhole(HYPHEN_WORD_RE, t) && !keepsLatin(t) {
                let parts = t.split(separator: "-", omittingEmptySubsequences: false)
                for (j, part) in parts.enumerated() {
                    if j > 0 { out.append("-") }
                    out.append(String(part))
                }
            } else {
                out.append(t)
            }
        }
        return out
    }

    internal func englishClauseIndices(_ toks: [String], keepSet: Set<String>? = nil) -> Set<Int> {
        struct SpanItem {
            let idx: Int
            let key: String
            let isC: Bool
            let isF: Bool
            let isSig: Bool
        }
        let active = keepSet ?? activeKeep
        var preserved: Set<Int> = []
        var span: [SpanItem] = []

        func flush() {
            let n = span.count
            if n < 2 {
                span.removeAll(keepingCapacity: true)
                return
            }
            var condA = false
            var funcCnt = 0
            var sigCnt = 0
            var distinctSig: Set<String> = []
            for j in 0..<n {
                let item = span[j]
                if item.isC && ((j > 0 && span[j - 1].isSig) || (j + 1 < n && span[j + 1].isSig)) {
                    condA = true
                }
                if item.isF { funcCnt += 1 }
                if item.isSig {
                    sigCnt += 1
                    distinctSig.insert(item.key)
                }
            }
            let condB = funcCnt >= 1 && distinctSig.count >= 2 && sigCnt * 5 >= n * 2
            if condA || condB {
                for item in span { preserved.insert(item.idx) }
            }
            span.removeAll(keepingCapacity: true)
        }

        for (i, t) in toks.enumerated() {
            let isBoundary = t == "." || t == "?" || t == "!" || t == "।" || t == "॥"
                || t.contains("\n") || t.contains("\r")
                || t.unicodeScalars.contains(where: isDeva)
            if isBoundary {
                flush()
                continue
            }
            if !regexMatchesWhole(EN_CLAUSE_WORD_RE, t) { continue }
            let key = normalizeKeepKey(t)
            if key.isEmpty { continue }
            if EN_CLAUSE_VETO.contains(key) {
                flush()
                continue
            }
            let isC = key.contains("'") && regexMatchesWhole(EN_CONTRACTION_RE, key)
            let isF = EN_CLAUSE_FUNC.contains(key)
            var isK = active.contains(key)
            if !isK && key.contains("-") {
                let stripped = key.replacingOccurrences(of: "-", with: "")
                if !stripped.isEmpty && active.contains(stripped) { isK = true }
            }
            span.append(SpanItem(idx: i, key: key, isC: isC, isF: isF, isSig: isF || isK || isC))
        }
        flush()
        return preserved
    }

    internal func englishClauseTokens(_ text: String, keepSet: Set<String>? = nil) -> [String] {
        let toks = expandTokens(regexFindAll(TOKEN_RE, text))
        let enIdx = englishClauseIndices(toks, keepSet: keepSet)
        return toks.enumerated().compactMap { enIdx.contains($0.offset) ? $0.element : nil }
    }

    // MARK: - Layer 3

    public func analyze(_ text: String, byakaran: Bool = true, lang: String = "ne") throws -> [TlmSeg] {
        let toks = expandTokens(regexFindAll(TOKEN_RE, text))
        let enIdx = englishClauseIndices(toks)
        var segs: [TlmSeg] = []
        var ranked: [Int: TlmRanked] = [:]
        // v11: numbers and Latin words around a word are context too, and a word on its own has no context to rescore it with
        let sent = toks.enumerated().filter { (i, t) in
            (!enIdx.contains(i) && isWord(t)) || (freqTab != nil && (t.firstScalar.map { sc in
                (sc.value >= 0x30 && sc.value <= 0x39)
                    || (sc.value >= 0x41 && sc.value <= 0x5A)
                    || (sc.value >= 0x61 && sc.value <= 0x7A)
            } ?? false))
        }.count >= 2
        let devaDigits: [Character] = ["०", "१", "२", "३", "४", "५", "६", "७", "८", "९"]

        for (i, t) in toks.enumerated() {
            if !enIdx.contains(i) && isWord(t) {
                let r = try rankWord(t, topn: 5, lang: lang, sent: sent, deep: true)
                ranked[segs.count] = r
                let o = r.first?.word ?? t
                let alts = [o] + r.map { $0.word }.filter { $0 != o }
                segs.append(TlmSeg(src: t, out: o, word: true, alts: alts, low: lexicon.frequency(of: o) == nil))
            } else if regexMatchesWhole(NUM_RE, t) && lang == "ne" {
                var out = ""
                for sc in t.unicodeScalars {
                    if sc.value >= 0x30 && sc.value <= 0x39 {
                        out.append(devaDigits[Int(sc.value - 0x30)])
                    } else {
                        out.append(Character(sc))
                    }
                }
                segs.append(TlmSeg(src: t, out: out, word: false))
            } else if t == "." {
                let nxt = (i + 1 < toks.count) ? toks[i + 1] : ""
                let prev = prevOf(segs, segs.count)
                let isDanda = (nxt.isEmpty || isWs(nxt)) && !prev.isEmpty && (prev.lastScalar.map(isDevl) ?? false) && !isNepaliAbbrev(prevNonWsRun(segs))
                segs.append(TlmSeg(src: t, out: isDanda ? "।" : t, word: false))
            } else {
                segs.append(TlmSeg(src: t, out: t, word: false))
            }
        }
        if !byakaran || lang != "ne" { return segs }
        if ctx != nil && !ranked.isEmpty && (sent || freqTab == nil) {
            ctxPass(&segs, ranked: ranked)
        }
        agree(&segs)
        return joinSegs(segs).res
    }

    private struct Joined {
        var res: [TlmSeg]
        var whereMap: [Int: Int]
        var head: [Int: Int]
    }

    private func joinSegs(_ segs: [TlmSeg]) -> Joined {
        var res: [TlmSeg] = []
        var whereMap: [Int: Int] = [:]
        var head: [Int: Int] = [:]

        for (i, g) in segs.enumerated() {
            let n = res.count
            if p.joinHon && g.word && hon.contains(g.out) && n >= 2 && res[n - 1].out == " " && !join.contains(res[n - 2].out) &&
                (res[n - 2].out.scalarEnds(with: "नु") || (par.contains(g.out) && regexContains(PAR_TAIL_RE, res[n - 2].out))) {
                res.removeLast()
                var pv = res.removeLast()
                if !pv.out.scalarEnds(with: "नु") { pv.out += "ु" }
                pv.out += g.out
                pv.src += " " + g.src
                pv.alts = [pv.out]
                res.append(pv)
                whereMap[i] = res.count - 1
            } else if g.word && regexContains(SAK_RE, g.out) && n >= 2 && res[n - 1].out == " " &&
                (res[n - 2].out.scalarEnds(with: "ि") || res[n - 2].out.scalarEnds(with: "ी")) &&
                res[n - 2].out.scalarCount >= 4 && !particles.contains(res[n - 2].out) {
                res.removeLast()
                var pv = res.removeLast()
                let base = pv.out.scalarEnds(with: "ी") ? pv.out.dropLastScalars(1) + "ि" : pv.out
                pv.out = base + g.out
                pv.src += " " + g.src
                pv.alts = [pv.out]
                res.append(pv)
                whereMap[i] = res.count - 1
            } else if g.word && join.contains(g.out) && n >= 2 && res[n - 1].out == " " &&
                (res[n - 2].out.lastScalar.map(isDevl) ?? false) && !join.contains(res[n - 2].out) {
                var nxt = ""
                if i + 1 < segs.count {
                    for j in (i + 1)..<segs.count where !isWs(segs[j].out) {
                        nxt = segs[j].out
                        break
                    }
                }
                let prevOut = res[n - 2].out
                let blocked =
                    (g.out == "को" && pronoun.contains(prevOut) && whoNext.contains(nxt)) ||
                    (g.out == "सँग" && (prevOut == "राम्रो" || prevOut == "नराम्रो")) ||
                    (g.out == "सँगै" && (sangaiNot.contains(where: { prevOut.scalarEnds(with: $0) }) || particles.contains(prevOut))) ||
                    (g.out == "तिर" && poss.contains(prevOut)) ||
                    (g.out == "प्रति" && (pratiNot.contains(prevOut) || prevOut.scalarEnds(with: "एको") || prevOut.scalarEnds(with: "एका") || prevOut.scalarEnds(with: "एकी") || particles.contains(prevOut))) ||
                    (g.out == "भन्दा" && (particles.contains(prevOut) || bhandaNot.contains(prevOut) || prevOut.scalarEnds(with: "एर"))) ||
                    (g.out == "मा" && (particles.contains(prevOut) || maJoinNot.contains(where: { prevOut.scalarEnds(with: $0) })))
                if blocked {
                    res.append(g)
                    whereMap[i] = res.count - 1
                    head[res.count - 1] = i
                } else {
                    res.removeLast()
                    var pv = res.removeLast()
                    let s = g.out
                    pv.out += s
                    pv.src += " " + g.src
                    pv.alts = [pv.out] + pv.alts.dropFirst().map { $0 + s }
                    res.append(pv)
                    whereMap[i] = res.count - 1
                }
            } else {
                res.append(g)
                whereMap[i] = res.count - 1
                head[res.count - 1] = i
            }
        }
        return Joined(res: res, whereMap: whereMap, head: head)
    }

    private func ctxSeq(_ res: [TlmSeg], _ V: [String: Int]) -> ([Int], [Int], [Int: Int]) {
        var ids: [Int] = []
        var sid: [Int] = []
        var pos: [Int: Int] = [:]
        var s = 0
        var fresh = true
        for (k, g) in res.enumerated() {
            let p = g.out
            if isWs(p) {
                if p.scalarContains("\n") && !fresh {
                    s += 1
                    fresh = true
                }
                continue
            }
            guard let first = p.firstScalar else { continue }
            let t: Int
            if ctxPunct.contains(p) {
                t = V[p]!
            } else if (first.value >= 0x30 && first.value <= 0x39) || (first.value >= 0x0966 && first.value <= 0x096F) {
                t = V["<num>"]!
            } else if (first.value >= 0x41 && first.value <= 0x5A) || (first.value >= 0x61 && first.value <= 0x7A) {
                t = V["<lat>"]!
            } else if isDevl(first) {
                t = V[p] ?? 1
            } else {
                continue
            }
            if fresh {
                ids.append(V["<bos>"]!)
                sid.append(s)
                fresh = false
            }
            pos[k] = ids.count
            ids.append(t)
            sid.append(s)
            if p == "।" || p == "?" || p == "!" {
                s += 1
                fresh = true
            }
        }
        return (ids, sid, pos)
    }

    private func ctxPass(_ segs: inout [TlmSeg], ranked: [Int: TlmRanked]) {
        guard let cx = ctx else { return }
        let V = cx.vocab
        var cClone: [TlmSeg]? = nil
        var cJn: Joined? = nil
        var cSeq: ([Int], [Int], [Int: Int])? = nil

        for i in ranked.keys.sorted() {
            let cands = ranked[i]!
            let tlo = segs[i].src.lowercased()
            if cands.count < 2 || lockWords.contains(tlo) { continue }
            if let dlo = direct[tlo], definitive.contains(tlo), cands[0].word == dlo[0] { continue }
            let top = cands[0].score
            let cs: TlmRanked
            if join.contains(cands[0].word) {
                let all = Array(cands.filter { top - $0.score <= p.ctxMargin }.prefix(5))
                if !all.contains(where: { !join.contains($0.word) }) { continue }
                cs = all
            } else {
                cs = Array(cands.filter { top - $0.score <= p.ctxMargin && !join.contains($0.word) }.prefix(5))
            }
            if cs.count < 2 { continue }
            if cClone == nil {
                var cl = segs
                agree(&cl)
                let j = joinSegs(cl)
                cClone = cl
                cJn = j
                cSeq = ctxSeq(j.res, V)
            }
            var jn = cJn!
            var seq = cSeq!
            var own = cClone![i].out
            if join.contains(own) {
                var tmp = cClone!
                if let nonJoin = cs.first(where: { !join.contains($0.word) }) {
                    tmp[i].out = nonJoin.word
                }
                jn = joinSegs(tmp)
                seq = ctxSeq(jn.res, V)
                own = tmp[i].out
            }
            guard let k = jn.whereMap[i], jn.head[k] == i else { continue }
            let ro = jn.res[k].out
            let suffix = ro.scalarStarts(with: own) ? ro.scalarSubstring(from: own.scalarCount) : ""
            let (ids, sid, pos) = seq
            guard let pp = pos[k] else { continue }
            var win = [Int](repeating: 0, count: 11)
            for idx in 0..<11 {
                let o = idx - 5
                if o == 0 {
                    win[idx] = 2
                } else {
                    let q = pp + o
                    if q >= 0 && q < ids.count && sid[q] == sid[pp] {
                        win[idx] = ids[q]
                    }
                }
            }
            let cid = cs.map { V[$0.word + suffix] ?? 1 }
            let known = cid.indices.filter { cid[$0] != 1 }
            if known.isEmpty { continue }
            let lg = cx.score(win: win, cand: cid)
            let temp = p.ctxTemp > 0.0 ? p.ctxTemp : 1.0
            let slg = lg.map { Double($0) / temp }
            let mx = known.map { slg[$0] }.max()!
            var sumExp = 0.0
            for idx in known { sumExp += exp(slg[idx] - mx) }
            let z = mx + log(sumExp)
            var lp = [Double](repeating: .nan, count: cs.count)
            for idx in 0..<cs.count where cid[idx] != 1 {
                let v = slg[idx] - z
                lp[idx] = p.ctxMinLp.isNaN ? v : max(v, p.ctxMinLp)
            }
            let floorVal = lp.filter { !$0.isNaN }.min()! - p.ctxUnk
            var bestIdx = 0
            var bestScore = cs[0].score + p.ctxBeta * (lp[0].isNaN ? floorVal : lp[0])
            for j in 1..<cs.count {
                let sc = cs[j].score + p.ctxBeta * (lp[j].isNaN ? floorVal : lp[j])
                if sc > bestScore {
                    bestScore = sc
                    bestIdx = j
                }
            }
            if cs[bestIdx].word != segs[i].out {
                let newOut = cs[bestIdx].word
                segs[i].out = newOut
                segs[i].alts = [newOut] + cands.map { $0.word }.filter { $0 != newOut }
                segs[i].low = lexicon.frequency(of: newOut) == nil
                cClone = nil
                cJn = nil
                cSeq = nil
            }
        }
    }

    private func prevOf(_ segs: [TlmSeg], _ i: Int) -> String {
        var j = i - 1
        while j >= 0 {
            let o = segs[j].out
            if o.scalarContains("\n") { return "" }
            if !isWs(o) { return o }
            j -= 1
        }
        return ""
    }

    private func prevNonWsRun(_ segs: [TlmSeg]) -> String {
        var start = segs.count
        while start > 0 && !segs[start - 1].out.isEmpty && !isWs(segs[start - 1].out) {
            start -= 1
        }
        guard start < segs.count else { return "" }
        var run = ""
        for j in start..<segs.count {
            run.append(segs[j].out)
        }
        return run
    }

    private func nextOut(_ segs: [TlmSeg], _ i: Int) -> String {
        if i + 1 < segs.count {
            for j in (i + 1)..<segs.count where !isWs(segs[j].out) {
                return segs[j].out
            }
        }
        return ""
    }

    private func nextSrc(_ segs: [TlmSeg], _ i: Int) -> String {
        if i + 1 < segs.count {
            for j in (i + 1)..<segs.count {
                if isWs(segs[j].out) { continue }
                return segs[j].word ? segs[j].src.lowercased() : ""
            }
        }
        return ""
    }

    private func nextMa(_ segs: [TlmSeg], _ i: Int) -> Bool {
        if i + 1 < segs.count {
            for j in (i + 1)..<segs.count {
                if isWs(segs[j].out) { continue }
                return segs[j].word && segs[j].src.lowercased() == "ma"
            }
        }
        return false
    }

    private func agree(_ segs: inout [TlmSeg]) {
        var subj: String? = nil
        var teach = false
        var lastSubj = -9

        for i in 0..<segs.count {
            var t = segs[i].out
            func put(_ v: String) {
                segs[i].out = v
                if v != t {
                    segs[i].alts = [v] + segs[i].alts.filter { $0 != v }
                }
                t = v
            }
            let srcL = segs[i].word ? segs[i].src.lowercased() : ""
            if segs[i].word && srcL == "ma" && (t == "म" || t == "मा") {
                let prev = prevOf(segs, i)
                let nx = nextOut(segs, i)
                let useMaPronoun = !(prev.scalarEnds(with: "एको") && (nx == "धन्यवाद" || nx == "आभारी")) &&
                    (maNext.contains(nx) || nx == "र" || prev.isEmpty || maPunct.contains(prev) || particles.contains(prev) || (join.contains(prev) && !maJoinExempt.contains(prev)) || maCaseSuffix.contains(where: { prev.scalarEnds(with: $0) }) || verbish.contains(where: { prev.scalarEnds(with: $0) }))
                put(useMaPronoun ? "म" : "मा")
            }
            if segs[i].word && regexMatchesWhole(PARA_RE, normRoman(srcL)) && (t == "पर" || t == "परा" || t == "पार" || t == "पारा") {
                var ns: TlmSeg? = nil
                if i + 1 < segs.count {
                    for j in (i + 1)..<segs.count where !isWs(segs[j].out) {
                        ns = segs[j]
                        break
                    }
                }
                if let ns = ns, ns.word && ns.src.lowercased() == "ma" { put("पारा") }
            }
            if segs[i].word && srcL == "khana" && (t == "खाना" || t == "खान") && khanNext.contains(nextSrc(segs, i)) {
                put("खान")
            }
            if segs[i].word && srcL == "baba" && t == "बाबा" && prevOf(segs, i) == "र" {
                put("बुबा")
            }
            if segs[i].word && srcL == "pani" && (t == "पनि" || t == "पानी") {
                let prev = prevOf(segs, i)
                let nxt = nextOut(segs, i)
                if (PANI_PREV.contains(prev) && PANI_NEXT.contains(nxt)) || (PANI_PREV2.contains(prev) && PANI_NEXT2.contains(nxt)) {
                    put("पानी")
                }
            }
            if !segs[i].word {
                if punct.contains(t) || t.scalarContains("\n") {
                    subj = nil
                    teach = false
                }
                continue
            }
            if t.scalarStarts(with: "शिक्षक") || t.scalarStarts(with: "गुरु") || t.scalarStarts(with: "मास्टर") { teach = true }
            if teach && t.scalarStarts(with: "पठाउ") { put("पढाउ" + t.scalarSubstring(from: 4)) }
            if t == "र" && subj == "1s" && lastSubj == i - 2 {
                subj = "1p"
                continue
            }
            if subj1p.contains(t) { subj = "1p"; lastSubj = i; continue }
            if subj1s.contains(t) { subj = "1s"; lastSubj = i; continue }
            if subj2.contains(t) { subj = "2"; lastSubj = i; continue }
            if reset.contains(t) {
                if !notSubjNext.contains(nextOut(segs, i)) { subj = nil }
                continue
            }
            if subj == "1p" && (t.scalarEnds(with: "छौ") || t.scalarEnds(with: "यौ") || t.scalarEnds(with: "ेनौ")) {
                segs[i].out = t + "ँ"
            } else if subj == "2" && (t.scalarEnds(with: "छौं") || t.scalarEnds(with: "यौं") || t.scalarEnds(with: "ेनौं") || t.scalarEnds(with: "छौँ") || t.scalarEnds(with: "यौँ") || t.scalarEnds(with: "ेनौँ")) {
                segs[i].out = t.dropLastScalars(1)
            } else if subj == "1s" && t.scalarEnds(with: "ए") && (lexicon.frequency(of: t) ?? 0) >= 3 && (lexicon.frequency(of: t + "ँ") ?? 0) >= 1 {
                segs[i].out = t + "ँ"
            } else if (subj == "1s" || nextMa(segs, i)) && t.scalarCount >= 3 && t.scalarEnds(with: "े") && t != "ले" && (lexicon.frequency(of: t + "ँ") ?? 0) >= 1 &&
                (!t.scalarEnds(with: "ने") || (t.scalar(at: t.scalarCount - 3) != "्" && (lexicon.frequency(of: t) ?? 0) < 50)) {
                segs[i].out = t + "ँ"
            } else if subj == "1s" && t.scalarCount >= 3 && t.scalarEnds(with: "थे") {
                segs[i].out = t + "ँ"
            } else if subj == "1s" && t.scalarEnds(with: "ये") && (lexicon.frequency(of: t.dropLastScalars(2) + "एँ") ?? 0) >= 20 {
                segs[i].out = t.dropLastScalars(2) + "एँ"
            }
            if t == "की" || t == "कि" {
                let prev = prevOf(segs, i)
                let nx = nextOut(segs, i)
                let validPrev = !prev.isEmpty && !clauseBreakPunct.contains(prev) && !particles.contains(prev) && !join.contains(prev) && !kiVerb.contains(where: { prev.scalarEnds(with: $0) })
                segs[i].out = (validPrev && (kiFemNext.contains(nx) || srcL == "kii" || srcL == "kee")) ? "की" : "कि"
            }
            if segs[i].out != t {
                let newOut = segs[i].out
                segs[i].alts = [newOut] + segs[i].alts.filter { $0 != newOut }
            }
        }
    }

    // MARK: - Keyboard (IME) API

    private func leftSegs(_ left: String) -> [TlmSeg] {
        let tail: String
        if left.scalarCount > 160 {
            tail = left.scalarSubstring(from: left.scalarCount - 160)
        } else {
            tail = left
        }
        let allToks = regexFindAll(LEFT_TOKEN_RE, tail)
        let toks = allToks.count > 14 ? Array(allToks.suffix(14)) : allToks
        var segs: [TlmSeg] = []
        segs.reserveCapacity(toks.count + 1)
        for t in toks {
            if isWs(t) {
                segs.append(TlmSeg(src: t, out: t.scalarContains("\n") ? "\n" : t, word: false))
            } else if punct.contains(t) || t == ":" {
                segs.append(TlmSeg(src: t, out: t, word: false))
            } else {
                segs.append(TlmSeg(src: t, out: t, word: true))
            }
        }
        return segs
    }

    public func suggest(
        left: String,
        roman: String,
        n: Int = 6,
        byakaran: Bool = true,
        deep: Bool = true,
        stale: (() -> Bool)? = nil
    ) throws -> TlmSuggestion {
        neural.stale = stale
        defer { neural.stale = nil }
        return try suggestInner(left: left, roman: roman, n: n, byakaran: byakaran, deep: deep)
    }

    private func suggestInner(left: String, roman: String, n: Int, byakaran: Bool, deep: Bool) throws -> TlmSuggestion {
        var segs = leftSegs(left)
        let i = segs.count
        let sent = segs.contains { seg in
            seg.word || (freqTab != nil && seg.out.unicodeScalars.contains { sc in
                (sc.value >= 0x30 && sc.value <= 0x39)
                    || (sc.value >= 0x41 && sc.value <= 0x5A)
                    || (sc.value >= 0x61 && sc.value <= 0x7A)
            })
        }
        let first = try rankWord(roman, topn: 12, lang: "ne", sent: sent, deep: deep)
        if first.isEmpty { return TlmSuggestion(words: [], joins: []) }
        segs.append(TlmSeg(src: roman, out: first[0].word, word: true, alts: first.map { $0.word }, low: lexicon.frequency(of: first[0].word) == nil))
        let rk: [Int: TlmRanked] = [i: first]
        if byakaran {
            if (sent || freqTab == nil) && ctx != nil && first.count >= 2 {
                ctxPass(&segs, ranked: rk)
            }
            let leftWords = ContextualReranker.extractLeftWords(left, maxWords: 4)
            if !leftWords.isEmpty && first.count >= 2 {
                let basePairs = first.map { ($0.word, $0.score) }
                let reranked = ContextualReranker.rerankCandidates(
                    basePairs,
                    leftContext: leftWords,
                    rightContext: nil,
                    roman: roman,
                    lm: bigramSource,
                    ctxTable: ctxTable
                )
                if let top = reranked.first, top.0 != first[0].word {
                    segs[i].out = top.0
                    segs[i].alts = reranked.map { $0.0 }
                    segs[i].low = lexicon.frequency(of: top.0) == nil
                }
            }
            agree(&segs)
        }
        let ranked = rk[i] ?? first
        var ordered = OrderedSet<String>()
        ordered.insert(segs[i].out)
        ordered.insert(contentsOf: segs[i].alts)
        for entry in ranked { ordered.insert(entry.word) }
        if ordered.count < n && roman.scalarCount >= 3 {
            for w in lexicon.completions(key: TlmKeys.rkey(roman), n: 3) {
                ordered.insert(w)
            }
        }
        let words = Array(ordered.array.prefix(n))
        var joins = [Bool](repeating: false, count: words.count)
        if byakaran && segs.count >= 3 && segs[i - 1].out == " " {
            for (j, w) in words.enumerated() {
                if !join.contains(w) && !hon.contains(w) && !regexContains(SAK_RE, w) { continue }
                var clone = segs
                clone[i].out = w
                let jn = joinSegs(clone)
                guard let k = jn.whereMap[i] else { continue }
                joins[j] = jn.head[k] != i
            }
        }
        return TlmSuggestion(words: words, joins: joins, pending: false)
    }

    private func inKeepNorm(_ k: String) -> Bool {
        if k.isEmpty { return false }
        if activeKeep.contains(k) { return true }
        let n1 = normRoman(k)
        if n1 != k {
            if activeKeep.contains(n1) { return true }
            let n2 = normRoman2(k)
            if n2 != n1 && activeKeep.contains(n2) { return true }
        }
        return false
    }

    public func keepsLatin(_ t: String) -> Bool {
        let k = normalizeKeepKey(t)
        if inKeepNorm(k) { return true }
        if k.contains("-") {
            if inKeepNorm(k.replacingOccurrences(of: "-", with: "")) { return true }
        }
        if k.contains("'") && regexMatchesWhole(EN_CONTRACTION_RE, k) { return true }
        if t.scalarCount >= 2 && t == t.uppercased() && t.unicodeScalars.contains(where: { $0.value >= 0x41 && $0.value <= 0x5A }) {
            if direct[k] != nil { return false }
            return k.scalarCount <= 4 || !k.unicodeScalars.contains(where: {
                $0 == "a" || $0 == "e" || $0 == "i" || $0 == "o" || $0 == "u"
            })
        }
        return false
    }

    public func transliterate(_ text: String, byakaran: Bool = true) throws -> String {
        try analyze(text, byakaran: byakaran).map { $0.out }.joined()
    }

    // MARK: - Phase 4: Contextual Reranker, Next-Word Prediction, Spatial Touch & Glide Typing

    private func getNextWordPredictor() -> NextWordPredictor {
        nwpLock.lock()
        if let existing = nextWordPredictor {
            nwpLock.unlock()
            return existing
        }
        let created = NextWordPredictor(lex: lexicon)
        nextWordPredictor = created
        nwpLock.unlock()
        return created
    }

    private func getGlideIndex() -> SpatialQwerty.GlideIndex {
        glideLock.lock()
        if let existing = glideIndex {
            glideLock.unlock()
            return existing
        }
        glideLock.unlock()

        let created = SpatialQwerty.GlideIndex.build(
            lex: lexicon,
            direct: direct,
            layout: .standard,
            maxLexWords: SpatialQwerty.glideMaxLexWords
        )
        glideLock.lock()
        if let existing = glideIndex {
            glideLock.unlock()
            return existing
        }
        glideIndex = created
        glideLock.unlock()
        return created
    }

    /// Top-`topK` spacebar next-word predictions given committed left Devanagari words.
    public func predictNext(leftWords: [String], topK: Int = 3) -> [String] {
        getNextWordPredictor().predictNext(
            leftContext: leftWords,
            limit: topK,
            lm: bigramSource,
            ctxTable: ctxTable
        )
    }

    /// 1-word retrospective disambiguation for an auto-committed previous word when `nextWord`
    /// is committed. Returns the replacement word if strongly disambiguated, or `nil` otherwise.
    ///
    /// Callers MUST NOT invoke this when the previous word was explicitly chosen by the user.
    public func rerankPreviousWord(
        prevCommitted: String,
        prevRoman: String,
        prevLeftWords: [String],
        nextWord: String
    ) throws -> String? {
        guard !prevCommitted.isEmpty,
              !prevRoman.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !nextWord.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return nil
        }
        if keepsLatin(prevRoman) { return nil }
        let base = try rankWord(prevRoman, topn: 8, lang: "ne", sent: !prevLeftWords.isEmpty, deep: true)
        guard base.count >= 2 else { return nil }
        return ContextualReranker.rerankPreviousWord(
            prevCommitted: prevCommitted,
            prevBaseCandidates: base.map { ($0.word, $0.score) },
            prevLeftContext: prevLeftWords,
            prevRoman: prevRoman,
            nextWord: nextWord,
            lm: bigramSource,
            ctxTable: ctxTable
        )
    }

    private func lexHitPrior(_ roman: String) -> (Bool, Double) {
        let rl = roman.lowercased()
        if direct[rl] != nil { return (true, 2.5) }
        if keepsLatin(rl) { return (true, 1.5) }
        let rk = TlmKeys.rkey(rl)
        if rk.isEmpty { return (false, 0.0) }
        if let f0 = lexicon.fullWords(for: rk, limit: 1).first {
            let f = Double(lexicon.frequency(of: f0) ?? 1)
            return (true, 0.20 * log1p(f))
        }
        let nk = TlmKeys.nokey(rk)
        if let n0 = lexicon.nnWords(for: nk, limit: 1).first {
            let f = Double(lexicon.frequency(of: n0) ?? 1)
            return (true, 0.15 * log1p(f))
        }
        let chars = Array(rl)
        let n = chars.count
        if n >= 4 {
            let start = max(2, n - 12)
            for k in start..<(n - 1) {
                let suf = String(chars[k...])
                if suffixRomanSet.contains(suf) {
                    let stemRk = TlmKeys.rkey(String(chars[0..<k]))
                    if !stemRk.isEmpty, let s0 = lexicon.fullWords(for: stemRk, limit: 1).first {
                        let f = Double(lexicon.frequency(of: s0) ?? 1)
                        return (true, 0.12 * log1p(f))
                    }
                }
            }
        }
        return (false, 0.0)
    }

    /// 2D QWERTY spatial touch Gaussian decoder mirroring `transliteration#135`.
    ///
    /// Clean-tap zero-regression guarantee: when all taps are within `eps <= 1e-4` of key centers,
    /// spatial expansion is bypassed completely and standard `rankWord` + contextual reranking runs.
    public func spatialDecode(
        taps: [SpatialPoint],
        leftWords: [String] = [],
        rightContext: String? = nil,
        limit: Int = 6,
        normalized: Bool = true,
        layout: SpatialQwerty.QwertyLayout = .standard,
        sigmaX: Double = 0.55,
        sigmaY: Double = 0.65
    ) throws -> [(String, Double)] {
        guard !taps.isEmpty else { return [] }
        let kLim = max(1, limit)
        let (isClean, s0) = layout.isCleanTapSequence(taps, normalized: normalized, eps: 1e-4)
        guard !s0.isEmpty else { return [] }

        let leftClean = leftWords.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        let rightClean: String? = {
            guard let r = rightContext?.trimmingCharacters(in: .whitespacesAndNewlines), !r.isEmpty else { return nil }
            return r
        }()
        let hasCtx = !leftClean.isEmpty || rightClean != nil

        if isClean {
            if !isWord(s0) { return [(s0, 0.0)] }
            let base = try rankWord(s0, topn: max(kLim, 8), lang: "ne", sent: hasCtx, deep: true).map { ($0.word, $0.score) }
            if hasCtx && base.count >= 2 {
                return Array(ContextualReranker.rerankCandidates(
                    base,
                    leftContext: leftClean,
                    rightContext: rightClean,
                    roman: s0,
                    lm: bigramSource,
                    ctxTable: ctxTable
                ).prefix(kLim))
            }
            return Array(base.prefix(kLim))
        }

        let (_, maxD) = layout.nearestString(taps, normalized: normalized, sigmaX: sigmaX, sigmaY: sigmaY)
        if !isWord(s0) && maxD <= 0.42 { return [(s0, 0.0)] }

        let hyps = SpatialQwerty.spatialKeyHypotheses(
            taps: taps,
            layout: layout,
            normalized: normalized,
            sigmaX: sigmaX,
            sigmaY: sigmaY,
            maxKeysPerTap: 3,
            maxDist: 1.65,
            beamWidth: 32,
            maxHypotheses: 28,
            minRelLp: -6.5
        )
        guard !hyps.isEmpty else { return [] }

        var selected: [(String, Double)] = [(s0, 0.0)]
        selected.reserveCapacity(7)
        var lexAlts: [(score: Double, str: String, lp: Double)] = []
        for (hStr, hLp) in hyps {
            if hStr == s0 { continue }
            let (hit, prior) = lexHitPrior(hStr)
            if hit { lexAlts.append((hLp + prior, hStr, hLp)) }
        }
        lexAlts.sort { a, b in
            a.score != b.score ? a.score > b.score : a.str < b.str
        }
        for alt in lexAlts.prefix(6) {
            selected.append((alt.str, alt.lp))
        }

        let spatialWeight = 1.8
        var bestByWord: [String: (Double, String)] = [:]
        for (hStr, hLp) in selected {
            if !isWord(hStr) {
                let sc = 6.0 + spatialWeight * hLp
                if let old = bestByWord[hStr] {
                    if sc > old.0 { bestByWord[hStr] = (sc, hStr) }
                } else {
                    bestByWord[hStr] = (sc, hStr)
                }
                continue
            }
            let ranked = try rankWord(hStr, topn: max(kLim, 6), lang: "ne", sent: hasCtx, deep: true)
            for r in ranked {
                let sc = r.score + spatialWeight * hLp
                if let old = bestByWord[r.word] {
                    if sc > old.0 { bestByWord[r.word] = (sc, hStr) }
                } else {
                    bestByWord[r.word] = (sc, hStr)
                }
            }
        }

        let merged = bestByWord.map { ($0.key, $0.value.0) }.sorted { a, b in
            a.1 != b.1 ? a.1 > b.1 : a.0 < b.0
        }
        if merged.isEmpty { return [(s0, 0.0)] }

        if hasCtx && merged.count >= 2 {
            let topRoman = bestByWord[merged[0].0]?.1
            return Array(ContextualReranker.rerankCandidates(
                Array(merged.prefix(max(kLim, 8))),
                leftContext: leftClean,
                rightContext: rightClean,
                roman: topRoman,
                lm: bigramSource,
                ctxTable: ctxTable
            ).prefix(kLim))
        }
        return Array(merged.prefix(kLim))
    }

    /// Return up to `limit` Devanagari candidates for a 2D QWERTY tap sequence.
    public func spatialSuggest(
        taps: [SpatialPoint],
        leftWords: [String] = [],
        rightContext: String? = nil,
        limit: Int = 6,
        normalized: Bool = true,
        layout: SpatialQwerty.QwertyLayout = .standard
    ) throws -> [String] {
        try spatialDecode(
            taps: taps,
            leftWords: leftWords,
            rightContext: rightContext,
            limit: limit,
            normalized: normalized,
            layout: layout
        ).map { $0.0 }
    }

    /// Decode a 2D QWERTY glide/swipe polyline into ranked `(word, score)` Devanagari candidates.
    public func glideDecode(
        path: [SpatialPoint],
        leftWords: [String] = [],
        rightContext: String? = nil,
        limit: Int = 6,
        normalized: Bool = true
    ) -> [(String, Double)] {
        guard !path.isEmpty else { return [] }
        let kLim = max(1, limit)
        if path.count == 1 {
            return (try? spatialDecode(
                taps: path,
                leftWords: leftWords,
                rightContext: rightContext,
                limit: kLim,
                normalized: normalized
            )) ?? []
        }
        let idx = getGlideIndex()
        let raw = idx.decodePath(path, normalized: normalized, limit: max(kLim, 8))
        guard !raw.isEmpty else { return [] }

        let leftClean = leftWords.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        let rightClean: String? = {
            guard let r = rightContext?.trimmingCharacters(in: .whitespacesAndNewlines), !r.isEmpty else { return nil }
            return r
        }()
        let hasCtx = !leftClean.isEmpty || rightClean != nil
        if !hasCtx {
            return raw.prefix(kLim).map { ($0.word, $0.score) }
        }

        var byWord: [String: Double] = [:]
        byWord.reserveCapacity(raw.count * 2)
        for hit in raw { byWord[hit.word] = hit.score }
        let topRoman = raw[0].roman
        for i in 0..<min(2, raw.count) {
            let hit = raw[i]
            let rk = TlmKeys.rkey(hit.roman)
            if rk.isEmpty { continue }
            let topF = max(lexicon.frequency(of: hit.word) ?? 1, 1)
            for sib in lexicon.fullWords(for: rk, limit: 4) {
                if byWord[sib] != nil { continue }
                let sf = lexicon.frequency(of: sib) ?? 0
                if sf >= max(topF / 40, 20) {
                    let sibSc = hit.score - 0.35 + 0.15 * (log1p(Double(sf)) - log1p(Double(topF)))
                    byWord[sib] = sibSc
                }
            }
        }

        let cands = byWord.map { ($0.key, $0.value) }.sorted { a, b in
            a.1 != b.1 ? a.1 > b.1 : a.0 < b.0
        }.prefix(max(kLim, 10))

        return Array(ContextualReranker.rerankCandidates(
            Array(cands),
            leftContext: leftClean,
            rightContext: rightClean,
            roman: topRoman,
            lm: bigramSource,
            ctxTable: ctxTable
        ).prefix(kLim))
    }

    /// Return up to `limit` Devanagari candidates for a 2D QWERTY glide/swipe polyline.
    public func glideSuggest(
        path: [SpatialPoint],
        leftWords: [String] = [],
        rightContext: String? = nil,
        limit: Int = 6,
        normalized: Bool = true
    ) -> [String] {
        glideDecode(
            path: path,
            leftWords: leftWords,
            rightContext: rightContext,
            limit: limit,
            normalized: normalized
        ).map { $0.0 }
    }
}
