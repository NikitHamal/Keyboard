import Foundation

public enum MappedTlmLexiconError: Error, CustomStringConvertible {
    case truncated
    case invalidHeader
    case invalidDirectory
    case checksumMismatch(expected: UInt32, actual: UInt32)
    case sourceFingerprintMismatch

    public var description: String {
        switch self {
        case .truncated:
            return "Truncated binary lexicon"
        case .invalidHeader:
            return "Unsupported binary lexicon header (expected TLX2)"
        case .invalidDirectory:
            return "Invalid or out-of-bounds TLX2 index directory"
        case .checksumMismatch(let expected, let actual):
            return "Invalid binary lexicon checksum (expected \(expected), got \(actual))"
        case .sourceFingerprintMismatch:
            return "Binary lexicon fingerprint mismatch with source TSV"
        }
    }
}

/// Zero-copy memory-mapped binary lexicon (`TLX2`) performing binary-search lookups
/// directly on read-only mapped `Data` pages without allocating heap dictionaries.
public final class MappedTlmLexicon: TlmLexiconProtocol, @unchecked Sendable {
    private static let headerSize = 12
    private static let directorySize = 44
    private static let footerSize = 4
    private static let maxEntries = 2_000_000

    private let data: Data
    private let payloadEnd: Int
    public let wordCount: Int
    public let fullCount: Int
    public let extraNnCount: Int
    public let snapCount: Int
    private let wordOffsetsPos: Int
    private let wordsByTextPos: Int
    private let fullOffsetsPos: Int
    private let extraNnOffsetsPos: Int
    private let snapByKeyPos: Int

    public init(
        data: Data,
        expectedSourceSize: Int? = nil,
        expectedSourceCRC32: UInt32? = nil
    ) throws {
        let minSize = Self.headerSize + Self.directorySize + Self.footerSize
        guard data.count >= minSize else {
            throw MappedTlmLexiconError.truncated
        }

        let parsed: (
            payloadEnd: Int,
            wordCount: Int,
            fullCount: Int,
            extraNnCount: Int,
            snapCount: Int,
            wordOffsetsPos: Int,
            wordsByTextPos: Int,
            fullOffsetsPos: Int,
            extraNnOffsetsPos: Int,
            snapByKeyPos: Int
        ) = try data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else {
                throw MappedTlmLexiconError.truncated
            }
            let total = raw.count
            guard base[0] == UInt8(ascii: "T"),
                  base[1] == UInt8(ascii: "L"),
                  base[2] == UInt8(ascii: "X"),
                  base[3] == UInt8(ascii: "2") else {
                throw MappedTlmLexiconError.invalidHeader
            }

            let limit = total - Self.footerSize
            let storedCrc = Self.readUInt32LE(base, at: limit)
            var crc = TlmCRC32()
            crc.update(base, count: limit)
            guard storedCrc == crc.value else {
                throw MappedTlmLexiconError.checksumMismatch(expected: crc.value, actual: storedCrc)
            }

            let sourceSize = Int(Self.readUInt32LE(base, at: 4))
            let sourceCrc = Self.readUInt32LE(base, at: 8)
            if let expSize = expectedSourceSize, let expCrc = expectedSourceCRC32 {
                guard sourceSize == expSize && sourceCrc == expCrc else {
                    throw MappedTlmLexiconError.sourceFingerprintMismatch
                }
            }

            let dirPos = limit - Self.directorySize
            guard base[limit - 4] == UInt8(ascii: "I"),
                  base[limit - 3] == UInt8(ascii: "D"),
                  base[limit - 2] == UInt8(ascii: "X"),
                  base[limit - 1] == UInt8(ascii: "2") else {
                throw MappedTlmLexiconError.invalidDirectory
            }

            let payloadEnd = Int(Self.readUInt32LE(base, at: dirPos))
            let wordCount = Int(Self.readUInt32LE(base, at: dirPos + 4))
            let fullCount = Int(Self.readUInt32LE(base, at: dirPos + 8))
            let extraNnCount = Int(Self.readUInt32LE(base, at: dirPos + 12))
            let snapCount = Int(Self.readUInt32LE(base, at: dirPos + 16))
            let wordOffsetsPos = Int(Self.readUInt32LE(base, at: dirPos + 20))
            let wordsByTextPos = Int(Self.readUInt32LE(base, at: dirPos + 24))
            let fullOffsetsPos = Int(Self.readUInt32LE(base, at: dirPos + 28))
            let extraNnOffsetsPos = Int(Self.readUInt32LE(base, at: dirPos + 32))
            let snapByKeyPos = Int(Self.readUInt32LE(base, at: dirPos + 36))

            guard payloadEnd >= Self.headerSize, payloadEnd <= dirPos,
                  (0...Self.maxEntries).contains(wordCount),
                  (0...Self.maxEntries).contains(fullCount),
                  (0...Self.maxEntries).contains(extraNnCount),
                  (0...Self.maxEntries).contains(snapCount) else {
                throw MappedTlmLexiconError.invalidDirectory
            }

            func validTable(_ pos: Int, count: Int, stride: Int) -> Bool {
                guard pos >= payloadEnd, pos <= dirPos else { return false }
                let (bytes, overflow) = count.multipliedReportingOverflow(by: stride)
                guard !overflow else { return false }
                return pos + bytes <= dirPos
            }

            guard validTable(wordOffsetsPos, count: wordCount, stride: 8),
                  validTable(wordsByTextPos, count: wordCount, stride: 4),
                  validTable(fullOffsetsPos, count: fullCount, stride: 4),
                  validTable(extraNnOffsetsPos, count: extraNnCount, stride: 4),
                  validTable(snapByKeyPos, count: snapCount, stride: 8) else {
                throw MappedTlmLexiconError.invalidDirectory
            }

            return (
                payloadEnd,
                wordCount,
                fullCount,
                extraNnCount,
                snapCount,
                wordOffsetsPos,
                wordsByTextPos,
                fullOffsetsPos,
                extraNnOffsetsPos,
                snapByKeyPos
            )
        }

        self.data = data
        self.payloadEnd = parsed.payloadEnd
        self.wordCount = parsed.wordCount
        self.fullCount = parsed.fullCount
        self.extraNnCount = parsed.extraNnCount
        self.snapCount = parsed.snapCount
        self.wordOffsetsPos = parsed.wordOffsetsPos
        self.wordsByTextPos = parsed.wordsByTextPos
        self.fullOffsetsPos = parsed.fullOffsetsPos
        self.extraNnOffsetsPos = parsed.extraNnOffsetsPos
        self.snapByKeyPos = parsed.snapByKeyPos
    }

    // MARK: - TlmLexiconProtocol

    public func frequency(of word: String) -> Int? {
        guard wordCount > 0 else { return nil }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return nil }
            return Self.withUTF8Bytes(word) { queryPtr, queryCount in
                searchFrequency(base: base, query: queryPtr, queryCount: queryCount)
            }
        }
    }

    public func fullWords(for key: String, limit: Int) -> [String] {
        guard fullCount > 0, limit > 0 else { return [] }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return [] }
            let foundPos = Self.withUTF8Bytes(key) { queryPtr, queryCount in
                searchOffsetTable(base: base, tablePos: fullOffsetsPos, count: fullCount, query: queryPtr, queryCount: queryCount)
            }
            guard var pos = foundPos,
                  let sizeAndFlag = readVarInt(base, pos: &pos, limit: payloadEnd) else {
                return []
            }
            let bucketSize = sizeAndFlag >> 1
            return decodeWordBucket(base: base, pos: &pos, count: min(bucketSize, limit))
        }
    }

    public func nnWords(for key: String, limit: Int) -> [String] {
        guard limit > 0 else { return [] }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return [] }
            return Self.withUTF8Bytes(key) { queryPtr, queryCount in
                if extraNnCount > 0,
                   var pos = searchOffsetTable(base: base, tablePos: extraNnOffsetsPos, count: extraNnCount, query: queryPtr, queryCount: queryCount),
                   let bucketSize = readVarInt(base, pos: &pos, limit: payloadEnd) {
                    return decodeWordBucket(base: base, pos: &pos, count: min(bucketSize, limit))
                }
                if fullCount > 0,
                   var pos = searchOffsetTable(base: base, tablePos: fullOffsetsPos, count: fullCount, query: queryPtr, queryCount: queryCount),
                   let sizeAndFlag = readVarInt(base, pos: &pos, limit: payloadEnd),
                   (sizeAndFlag & 1) != 0 {
                    let bucketSize = sizeAndFlag >> 1
                    return decodeWordBucket(base: base, pos: &pos, count: min(bucketSize, limit))
                }
                return []
            }
        }
    }

    public func snapWord(for key: String) -> String? {
        guard snapCount > 0 else { return nil }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return nil }
            return Self.withUTF8Bytes(key) { queryPtr, queryCount in
                var lo = 0
                var hi = snapCount
                while lo < hi {
                    let mid = (lo + hi) >> 1
                    let entryPos = snapByKeyPos + mid * 8
                    let keyOffset = Int(Self.readUInt32LE(base, at: entryPos + 4))
                    var pos = keyOffset
                    guard let len = readVarInt(base, pos: &pos, limit: payloadEnd),
                          pos + len <= payloadEnd else {
                        return nil
                    }
                    let cmp = Self.compareBytes(base.advanced(by: pos), len, queryPtr, queryCount)
                    if cmp < 0 {
                        lo = mid + 1
                    } else if cmp > 0 {
                        hi = mid
                    } else {
                        let wid = Int(Self.readUInt32LE(base, at: entryPos))
                        return decodeWord(base: base, wid: wid)
                    }
                }
                return nil
            }
        }
    }

    public func completions(key: String, n: Int) -> [String] {
        guard fullCount > 0, n > 0 else { return [] }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return [] }
            return Self.withUTF8Bytes(key) { queryPtr, queryCount in
                var lo = 0
                var hi = fullCount
                while lo < hi {
                    let mid = (lo + hi) >> 1
                    let entryOffset = Int(Self.readUInt32LE(base, at: fullOffsetsPos + mid * 4))
                    var pos = entryOffset
                    guard let len = readVarInt(base, pos: &pos, limit: payloadEnd),
                          pos + len <= payloadEnd else {
                        return []
                    }
                    if Self.compareBytes(base.advanced(by: pos), len, queryPtr, queryCount) < 0 {
                        lo = mid + 1
                    } else {
                        hi = mid
                    }
                }

                var top: [(wid: Int, freq: Int)] = []
                top.reserveCapacity(n)
                var scanned = 0
                while lo < fullCount && scanned < 700 {
                    let entryOffset = Int(Self.readUInt32LE(base, at: fullOffsetsPos + lo * 4))
                    var pos = entryOffset
                    guard let keyLen = readVarInt(base, pos: &pos, limit: payloadEnd),
                          pos + keyLen <= payloadEnd else {
                        break
                    }
                    if !Self.hasPrefixBytes(base.advanced(by: pos), keyLen, queryPtr, queryCount) {
                        break
                    }
                    lo += 1
                    scanned += 1
                    if keyLen == queryCount {
                        continue
                    }
                    pos += keyLen
                    guard let sizeAndFlag = readVarInt(base, pos: &pos, limit: payloadEnd) else {
                        break
                    }
                    let limit = min(2, sizeAndFlag >> 1)
                    var prev = 0
                    for _ in 0..<limit {
                        guard let delta = readVarInt(base, pos: &pos, limit: payloadEnd) else { break }
                        let wid = prev + delta
                        prev = wid
                        guard wid >= 0, wid < wordCount else { break }
                        let f = Int(Self.readUInt32LE(base, at: wordOffsetsPos + wid * 8 + 4))
                        var insertPos = top.count
                        while insertPos > 0 && top[insertPos - 1].freq < f {
                            insertPos -= 1
                        }
                        if insertPos >= n { continue }
                        if top.count == n { top.removeLast() }
                        top.insert((wid, f), at: insertPos)
                    }
                }

                var out: [String] = []
                out.reserveCapacity(top.count)
                for item in top {
                    if let w = decodeWord(base: base, wid: item.wid) {
                        out.append(w)
                    }
                }
                return out
            }
        }
    }

    // MARK: - Low-level Mapped Helpers

    @inline(__always)
    private static func withUTF8Bytes<R>(_ s: String, _ body: (UnsafePointer<UInt8>?, Int) -> R) -> R {
        if let result = s.utf8.withContiguousStorageIfAvailable({ buf in
            body(buf.baseAddress, buf.count)
        }) {
            return result
        }
        let bytes = Array(s.utf8)
        return bytes.withUnsafeBufferPointer { buf in
            body(buf.baseAddress, buf.count)
        }
    }

    private func searchFrequency(
        base: UnsafePointer<UInt8>,
        query: UnsafePointer<UInt8>?,
        queryCount: Int
    ) -> Int? {
        var lo = 0
        var hi = wordCount
        while lo < hi {
            let mid = (lo + hi) >> 1
            let wid = Int(Self.readUInt32LE(base, at: wordsByTextPos + mid * 4))
            guard wid >= 0, wid < wordCount else { return nil }
            let wordMetaPos = wordOffsetsPos + wid * 8
            var pos = Int(Self.readUInt32LE(base, at: wordMetaPos))
            guard let len = readVarInt(base, pos: &pos, limit: payloadEnd),
                  pos + len <= payloadEnd else {
                return nil
            }
            let cmp = Self.compareBytes(base.advanced(by: pos), len, query, queryCount)
            if cmp < 0 {
                lo = mid + 1
            } else if cmp > 0 {
                hi = mid
            } else {
                return Int(Self.readUInt32LE(base, at: wordMetaPos + 4))
            }
        }
        return nil
    }

    private func searchOffsetTable(
        base: UnsafePointer<UInt8>,
        tablePos: Int,
        count: Int,
        query: UnsafePointer<UInt8>?,
        queryCount: Int
    ) -> Int? {
        var lo = 0
        var hi = count
        while lo < hi {
            let mid = (lo + hi) >> 1
            let entryOffset = Int(Self.readUInt32LE(base, at: tablePos + mid * 4))
            var pos = entryOffset
            guard let len = readVarInt(base, pos: &pos, limit: payloadEnd),
                  pos + len <= payloadEnd else {
                return nil
            }
            let cmp = Self.compareBytes(base.advanced(by: pos), len, query, queryCount)
            if cmp < 0 {
                lo = mid + 1
            } else if cmp > 0 {
                hi = mid
            } else {
                return pos + len
            }
        }
        return nil
    }

    private func decodeWordBucket(base: UnsafePointer<UInt8>, pos: inout Int, count: Int) -> [String] {
        var out: [String] = []
        out.reserveCapacity(count)
        var prev = 0
        for _ in 0..<count {
            guard let delta = readVarInt(base, pos: &pos, limit: payloadEnd) else { break }
            let wid = prev + delta
            prev = wid
            guard let w = decodeWord(base: base, wid: wid) else { break }
            out.append(w)
        }
        return out
    }

    private func decodeWord(base: UnsafePointer<UInt8>, wid: Int) -> String? {
        guard wid >= 0, wid < wordCount else { return nil }
        var pos = Int(Self.readUInt32LE(base, at: wordOffsetsPos + wid * 8))
        guard let len = readVarInt(base, pos: &pos, limit: payloadEnd),
              pos + len <= payloadEnd else {
            return nil
        }
        let slice = UnsafeBufferPointer(start: base.advanced(by: pos), count: len)
        return String(decoding: slice, as: UTF8.self)
    }

    @inline(__always)
    private func readVarInt(_ base: UnsafePointer<UInt8>, pos: inout Int, limit: Int) -> Int? {
        guard pos < limit else { return nil }
        let b0 = Int(base[pos])
        pos += 1
        if b0 < 0x80 { return b0 }
        var result = b0 & 0x7F
        var shift = 7
        while true {
            guard pos < limit, shift <= 28 else { return nil }
            let b = Int(base[pos])
            pos += 1
            result |= (b & 0x7F) << shift
            if b < 0x80 { return result }
            shift += 7
        }
    }

    @inline(__always)
    private static func readUInt32LE(_ base: UnsafePointer<UInt8>, at offset: Int) -> UInt32 {
        UInt32(base[offset])
            | (UInt32(base[offset + 1]) << 8)
            | (UInt32(base[offset + 2]) << 16)
            | (UInt32(base[offset + 3]) << 24)
    }

    @inline(__always)
    private static func compareBytes(
        _ a: UnsafePointer<UInt8>,
        _ aLen: Int,
        _ b: UnsafePointer<UInt8>?,
        _ bLen: Int
    ) -> Int {
        let n = min(aLen, bLen)
        if let b = b {
            for i in 0..<n {
                let ca = a[i]
                let cb = b[i]
                if ca != cb { return ca < cb ? -1 : 1 }
            }
        }
        if aLen == bLen { return 0 }
        return aLen < bLen ? -1 : 1
    }

    @inline(__always)
    private static func hasPrefixBytes(
        _ a: UnsafePointer<UInt8>,
        _ aLen: Int,
        _ prefix: UnsafePointer<UInt8>?,
        _ prefixLen: Int
    ) -> Bool {
        guard aLen >= prefixLen else { return false }
        guard let prefix = prefix, prefixLen > 0 else { return true }
        for i in 0..<prefixLen {
            if a[i] != prefix[i] { return false }
        }
        return true
    }
}
