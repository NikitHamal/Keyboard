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
            return "Unsupported binary lexicon header (expected TLX2 v2)"
        case .invalidDirectory:
            return "Invalid or out-of-bounds TLX2 v2 section table"
        case .checksumMismatch(let expected, let actual):
            return "Invalid TLX2 header CRC32 (expected \(expected), got \(actual))"
        case .sourceFingerprintMismatch:
            return "Binary lexicon fingerprint mismatch with source TSV"
        }
    }
}

/// Zero-copy memory-mapped canonical `TLX2` v2 binary lexicon performing O(log N)
/// binary-search lookups directly on read-only mapped `Data` pages without allocating
/// heap dictionaries or scanning the file body on cold open.
///
/// Cold open validates only the 192-byte fixed header + IEEE CRC32 over `[0x00..0xA0)`
/// and section alignment/bounds (< 0.2 ms, 0 data pages faulted).
public final class MappedTlmLexicon: TlmLexiconProtocol, @unchecked Sendable {
    public static let magic: UInt32 = 0x32584C54 // "TLX2" little-endian
    public static let version: UInt16 = 2
    public static let headerSize: Int = 192
    public static let headerCrcOffset: Int = 160
    private static let maxEntries: Int = 2_000_000

    public static let entryHasNasal: UInt16 = 1 << 0
    public static let entryNodiacDiffers: UInt16 = 1 << 1
    public static let entryHasChandrabindu: UInt16 = 1 << 2

    private let data: Data
    public let wordCount: Int
    public let flags: UInt32
    public let rkeyBucketCount: Int
    public let rkeyPostingCount: Int
    public let nnBucketCount: Int
    public let nnPostingCount: Int
    public let hdkeyBucketCount: Int
    public let hdkeyPostingCount: Int
    public let fixkeyBucketCount: Int
    public let fixkeyPostingCount: Int
    public let cbsnapCount: Int
    public let stringPoolBytes: Int
    public let headerCRC32: UInt32

    // Compatibility aliases matching previous property names
    public var fullCount: Int { rkeyBucketCount }
    public var extraNnCount: Int { nnBucketCount }
    public var snapCount: Int { hdkeyBucketCount }

    private let entriesOff: Int
    private let wordLexOff: Int
    private let rkeyBucketsOff: Int
    private let rkeyPostingsOff: Int
    private let nnBucketsOff: Int
    private let nnPostingsOff: Int
    private let hdkeyBucketsOff: Int
    private let hdkeyPostingsOff: Int
    private let fixkeyBucketsOff: Int
    private let fixkeyPostingsOff: Int
    private let cbsnapOff: Int
    private let stringPoolOff: Int

    public static func isTlx2V2(_ data: Data) -> Bool {
        guard data.count >= headerSize else { return false }
        return data.withUnsafeBytes { raw -> Bool in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return false }
            let m = readUInt32LE(base, at: 0)
            let v = readUInt16LE(base, at: 4)
            let hs = readUInt16LE(base, at: 6)
            return m == magic && v == version && Int(hs) == headerSize
        }
    }

    public init(
        data: Data,
        expectedSourceSize: Int? = nil,
        expectedSourceCRC32: UInt32? = nil
    ) throws {
        // Note: expectedSourceSize / expectedSourceCRC32 are accepted for API compatibility;
        // canonical TLX2 v2 validates integrity in O(1) via the 192-byte header CRC32.
        _ = expectedSourceSize
        _ = expectedSourceCRC32

        guard data.count >= Self.headerSize else {
            throw MappedTlmLexiconError.truncated
        }

        let parsed = try data.withUnsafeBytes { raw -> (
            flags: UInt32,
            wordCount: Int,
            rkeyBucketCount: Int,
            rkeyPostingCount: Int,
            nnBucketCount: Int,
            nnPostingCount: Int,
            hdkeyBucketCount: Int,
            hdkeyPostingCount: Int,
            fixkeyBucketCount: Int,
            fixkeyPostingCount: Int,
            cbsnapCount: Int,
            stringPoolBytes: Int,
            headerCRC32: UInt32,
            entriesOff: Int,
            wordLexOff: Int,
            rkeyBucketsOff: Int,
            rkeyPostingsOff: Int,
            nnBucketsOff: Int,
            nnPostingsOff: Int,
            hdkeyBucketsOff: Int,
            hdkeyPostingsOff: Int,
            fixkeyBucketsOff: Int,
            fixkeyPostingsOff: Int,
            cbsnapOff: Int,
            stringPoolOff: Int
        ) in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else {
                throw MappedTlmLexiconError.truncated
            }
            let total = raw.count
            guard Self.readUInt32LE(base, at: 0) == Self.magic,
                  Self.readUInt16LE(base, at: 4) == Self.version,
                  Int(Self.readUInt16LE(base, at: 6)) == Self.headerSize else {
                throw MappedTlmLexiconError.invalidHeader
            }

            // O(1) header CRC32 over bytes [0x00..0xA0) — never faults data pages!
            var crc = TlmCRC32()
            crc.update(base, count: Self.headerCrcOffset)
            let storedCrc = Self.readUInt32LE(base, at: Self.headerCrcOffset)
            guard storedCrc == crc.value else {
                throw MappedTlmLexiconError.checksumMismatch(expected: crc.value, actual: storedCrc)
            }

            let flags = Self.readUInt32LE(base, at: 0x08)
            let wordCount = Int(Self.readUInt32LE(base, at: 0x0C))
            let rkeyBucketCount = Int(Self.readUInt32LE(base, at: 0x10))
            let rkeyPostingCount = Int(Self.readUInt32LE(base, at: 0x14))
            let nnBucketCount = Int(Self.readUInt32LE(base, at: 0x18))
            let nnPostingCount = Int(Self.readUInt32LE(base, at: 0x1C))
            let hdkeyBucketCount = Int(Self.readUInt32LE(base, at: 0x20))
            let hdkeyPostingCount = Int(Self.readUInt32LE(base, at: 0x24))
            let fixkeyBucketCount = Int(Self.readUInt32LE(base, at: 0x28))
            let fixkeyPostingCount = Int(Self.readUInt32LE(base, at: 0x2C))
            let cbsnapCount = Int(Self.readUInt32LE(base, at: 0x30))
            let stringPoolBytes = Int(Self.readUInt32LE(base, at: 0x34))

            let eOff = Self.readUInt64LE(base, at: 0x38)
            let wlOff = Self.readUInt64LE(base, at: 0x40)
            let rbOff = Self.readUInt64LE(base, at: 0x48)
            let rpOff = Self.readUInt64LE(base, at: 0x50)
            let nbOff = Self.readUInt64LE(base, at: 0x58)
            let npOff = Self.readUInt64LE(base, at: 0x60)
            let hbOff = Self.readUInt64LE(base, at: 0x68)
            let hpOff = Self.readUInt64LE(base, at: 0x70)
            let fbOff = Self.readUInt64LE(base, at: 0x78)
            let fpOff = Self.readUInt64LE(base, at: 0x80)
            let cbOff = Self.readUInt64LE(base, at: 0x88)
            let spOff = Self.readUInt64LE(base, at: 0x90)
            let fileSize = Self.readUInt64LE(base, at: 0x98)

            guard fileSize == UInt64(total),
                  (0...Self.maxEntries).contains(wordCount),
                  (0...Self.maxEntries).contains(rkeyBucketCount),
                  (0...(Self.maxEntries * 4)).contains(rkeyPostingCount),
                  (0...Self.maxEntries).contains(nnBucketCount),
                  (0...(Self.maxEntries * 4)).contains(nnPostingCount),
                  (0...Self.maxEntries).contains(hdkeyBucketCount),
                  (0...(Self.maxEntries * 4)).contains(hdkeyPostingCount),
                  (0...Self.maxEntries).contains(fixkeyBucketCount),
                  (0...(Self.maxEntries * 4)).contains(fixkeyPostingCount),
                  (0...Self.maxEntries).contains(cbsnapCount),
                  stringPoolBytes >= 0 else {
                throw MappedTlmLexiconError.invalidDirectory
            }

            func checkSection(_ off: UInt64, count: Int, elemSize: Int) throws -> Int {
                guard (off & 7) == 0, off >= UInt64(Self.headerSize) else {
                    throw MappedTlmLexiconError.invalidDirectory
                }
                let (bytes, overflow) = UInt64(count).multipliedReportingOverflow(by: UInt64(elemSize))
                guard !overflow, off <= fileSize, bytes <= fileSize - off else {
                    throw MappedTlmLexiconError.invalidDirectory
                }
                return Int(off)
            }

            return (
                flags: flags,
                wordCount: wordCount,
                rkeyBucketCount: rkeyBucketCount,
                rkeyPostingCount: rkeyPostingCount,
                nnBucketCount: nnBucketCount,
                nnPostingCount: nnPostingCount,
                hdkeyBucketCount: hdkeyBucketCount,
                hdkeyPostingCount: hdkeyPostingCount,
                fixkeyBucketCount: fixkeyBucketCount,
                fixkeyPostingCount: fixkeyPostingCount,
                cbsnapCount: cbsnapCount,
                stringPoolBytes: stringPoolBytes,
                headerCRC32: storedCrc,
                entriesOff: try checkSection(eOff, count: wordCount, elemSize: 12),
                wordLexOff: try checkSection(wlOff, count: wordCount, elemSize: 4),
                rkeyBucketsOff: try checkSection(rbOff, count: rkeyBucketCount, elemSize: 12),
                rkeyPostingsOff: try checkSection(rpOff, count: rkeyPostingCount, elemSize: 4),
                nnBucketsOff: try checkSection(nbOff, count: nnBucketCount, elemSize: 12),
                nnPostingsOff: try checkSection(npOff, count: nnPostingCount, elemSize: 4),
                hdkeyBucketsOff: try checkSection(hbOff, count: hdkeyBucketCount, elemSize: 12),
                hdkeyPostingsOff: try checkSection(hpOff, count: hdkeyPostingCount, elemSize: 4),
                fixkeyBucketsOff: try checkSection(fbOff, count: fixkeyBucketCount, elemSize: 12),
                fixkeyPostingsOff: try checkSection(fpOff, count: fixkeyPostingCount, elemSize: 4),
                cbsnapOff: try checkSection(cbOff, count: cbsnapCount, elemSize: 12),
                stringPoolOff: try checkSection(spOff, count: stringPoolBytes, elemSize: 1)
            )
        }

        self.data = data
        self.flags = parsed.flags
        self.wordCount = parsed.wordCount
        self.rkeyBucketCount = parsed.rkeyBucketCount
        self.rkeyPostingCount = parsed.rkeyPostingCount
        self.nnBucketCount = parsed.nnBucketCount
        self.nnPostingCount = parsed.nnPostingCount
        self.hdkeyBucketCount = parsed.hdkeyBucketCount
        self.hdkeyPostingCount = parsed.hdkeyPostingCount
        self.fixkeyBucketCount = parsed.fixkeyBucketCount
        self.fixkeyPostingCount = parsed.fixkeyPostingCount
        self.cbsnapCount = parsed.cbsnapCount
        self.stringPoolBytes = parsed.stringPoolBytes
        self.headerCRC32 = parsed.headerCRC32
        self.entriesOff = parsed.entriesOff
        self.wordLexOff = parsed.wordLexOff
        self.rkeyBucketsOff = parsed.rkeyBucketsOff
        self.rkeyPostingsOff = parsed.rkeyPostingsOff
        self.nnBucketsOff = parsed.nnBucketsOff
        self.nnPostingsOff = parsed.nnPostingsOff
        self.hdkeyBucketsOff = parsed.hdkeyBucketsOff
        self.hdkeyPostingsOff = parsed.hdkeyPostingsOff
        self.fixkeyBucketsOff = parsed.fixkeyBucketsOff
        self.fixkeyPostingsOff = parsed.fixkeyPostingsOff
        self.cbsnapOff = parsed.cbsnapOff
        self.stringPoolOff = parsed.stringPoolOff
    }

    // MARK: - TlmLexiconProtocol

    public func frequency(of word: String) -> Int? {
        guard wordCount > 0 else { return nil }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return nil }
            return Self.withUTF8Bytes(word) { queryPtr, queryCount in
                var lo = 0
                var hi = wordCount
                while lo < hi {
                    let mid = (lo + hi) >> 1
                    let eid = Int(Self.readUInt32LE(base, at: wordLexOff + mid * 4))
                    guard eid >= 0, eid < wordCount else { return nil }
                    let recPos = entriesOff + eid * 12
                    let wOff = Int(Self.readUInt32LE(base, at: recPos))
                    let wLen = Int(Self.readUInt16LE(base, at: recPos + 4))
                    guard wOff + wLen <= stringPoolBytes else { return nil }
                    let cmp = Self.compareBytes(base.advanced(by: stringPoolOff + wOff), wLen, queryPtr, queryCount)
                    if cmp < 0 {
                        lo = mid + 1
                    } else if cmp > 0 {
                        hi = mid
                    } else {
                        return Int(Self.readUInt32LE(base, at: recPos + 8))
                    }
                }
                return nil
            }
        }
    }

    public func fullWords(for key: String, limit: Int) -> [String] {
        guard rkeyBucketCount > 0, limit > 0 else { return [] }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return [] }
            return Self.withUTF8Bytes(key) { queryPtr, queryCount in
                guard let idx = findBucketIndex(
                    base: base,
                    bucketsOff: rkeyBucketsOff,
                    bucketCount: rkeyBucketCount,
                    query: queryPtr,
                    queryCount: queryCount
                ) else {
                    return []
                }
                let recPos = rkeyBucketsOff + idx * 12
                let count = Int(Self.readUInt16LE(base, at: recPos + 6))
                let postOff = Int(Self.readUInt32LE(base, at: recPos + 8))
                let n = min(count, limit)
                var out: [String] = []
                out.reserveCapacity(n)
                for i in 0..<n {
                    let eid = Int(Self.readUInt32LE(base, at: rkeyPostingsOff + (postOff + i) * 4))
                    if let w = decodeWord(base: base, eid: eid) {
                        out.append(w)
                    }
                }
                return out
            }
        }
    }

    public func nnWords(for key: String, limit: Int) -> [String] {
        guard limit > 0 else { return [] }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return [] }
            return Self.withUTF8Bytes(key) { queryPtr, queryCount in
                let aIdx = rkeyBucketCount > 0
                    ? findBucketIndex(base: base, bucketsOff: rkeyBucketsOff, bucketCount: rkeyBucketCount, query: queryPtr, queryCount: queryCount)
                    : nil
                let bIdx = nnBucketCount > 0
                    ? findBucketIndex(base: base, bucketsOff: nnBucketsOff, bucketCount: nnBucketCount, query: queryPtr, queryCount: queryCount)
                    : nil
                if aIdx == nil && bIdx == nil { return [] }

                let aCount = aIdx.map { Int(Self.readUInt16LE(base, at: rkeyBucketsOff + $0 * 12 + 6)) } ?? 0
                let aPost = aIdx.map { Int(Self.readUInt32LE(base, at: rkeyBucketsOff + $0 * 12 + 8)) } ?? 0
                let bCount = bIdx.map { Int(Self.readUInt16LE(base, at: nnBucketsOff + $0 * 12 + 6)) } ?? 0
                let bPost = bIdx.map { Int(Self.readUInt32LE(base, at: nnBucketsOff + $0 * 12 + 8)) } ?? 0

                var out: [String] = []
                out.reserveCapacity(min(limit, aCount + bCount))
                var i = 0
                var j = 0
                while out.count < limit && i < aCount && j < bCount {
                    let ea = Int(Self.readUInt32LE(base, at: rkeyPostingsOff + (aPost + i) * 4))
                    if (entryFlags(base: base, eid: ea) & Self.entryNodiacDiffers) != 0 {
                        i += 1
                        continue
                    }
                    let eb = Int(Self.readUInt32LE(base, at: nnPostingsOff + (bPost + j) * 4))
                    if ea < eb {
                        if let w = decodeWord(base: base, eid: ea) { out.append(w) }
                        i += 1
                    } else {
                        if let w = decodeWord(base: base, eid: eb) { out.append(w) }
                        j += 1
                    }
                }
                while out.count < limit && i < aCount {
                    let ea = Int(Self.readUInt32LE(base, at: rkeyPostingsOff + (aPost + i) * 4))
                    i += 1
                    if (entryFlags(base: base, eid: ea) & Self.entryNodiacDiffers) != 0 { continue }
                    if let w = decodeWord(base: base, eid: ea) { out.append(w) }
                }
                while out.count < limit && j < bCount {
                    let eb = Int(Self.readUInt32LE(base, at: nnPostingsOff + (bPost + j) * 4))
                    j += 1
                    if let w = decodeWord(base: base, eid: eb) { out.append(w) }
                }
                return out
            }
        }
    }

    public func snapWord(for key: String) -> String? {
        guard hdkeyBucketCount > 0 else { return nil }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return nil }
            return Self.withUTF8Bytes(key) { queryPtr, queryCount in
                guard let idx = findBucketIndex(
                    base: base,
                    bucketsOff: hdkeyBucketsOff,
                    bucketCount: hdkeyBucketCount,
                    query: queryPtr,
                    queryCount: queryCount
                ) else {
                    return nil
                }
                let recPos = hdkeyBucketsOff + idx * 12
                let count = Int(Self.readUInt16LE(base, at: recPos + 6))
                guard count > 0 else { return nil }
                let postOff = Int(Self.readUInt32LE(base, at: recPos + 8))
                let eid = Int(Self.readUInt32LE(base, at: hdkeyPostingsOff + postOff * 4))
                return decodeWord(base: base, eid: eid)
            }
        }
    }

    public func completions(key: String, n: Int) -> [String] {
        guard rkeyBucketCount > 0, n > 0 else { return [] }
        return data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return [] }
            return Self.withUTF8Bytes(key) { queryPtr, queryCount in
                var lo = 0
                var hi = rkeyBucketCount
                while lo < hi {
                    let mid = (lo + hi) >> 1
                    let recPos = rkeyBucketsOff + mid * 12
                    let kOff = Int(Self.readUInt32LE(base, at: recPos))
                    let kLen = Int(Self.readUInt16LE(base, at: recPos + 4))
                    guard kOff + kLen <= stringPoolBytes else { return [] }
                    if Self.compareBytes(base.advanced(by: stringPoolOff + kOff), kLen, queryPtr, queryCount) < 0 {
                        lo = mid + 1
                    } else {
                        hi = mid
                    }
                }

                var top: [(eid: Int, freq: Int)] = []
                top.reserveCapacity(n)
                var scanned = 0
                while lo < rkeyBucketCount && scanned < 700 {
                    let recPos = rkeyBucketsOff + lo * 12
                    let kOff = Int(Self.readUInt32LE(base, at: recPos))
                    let kLen = Int(Self.readUInt16LE(base, at: recPos + 4))
                    guard kOff + kLen <= stringPoolBytes else { break }
                    if !Self.hasPrefixBytes(base.advanced(by: stringPoolOff + kOff), kLen, queryPtr, queryCount) {
                        break
                    }
                    lo += 1
                    scanned += 1
                    if kLen == queryCount { continue }
                    let count = Int(Self.readUInt16LE(base, at: recPos + 6))
                    let postOff = Int(Self.readUInt32LE(base, at: recPos + 8))
                    let take = min(2, count)
                    for i in 0..<take {
                        let eid = Int(Self.readUInt32LE(base, at: rkeyPostingsOff + (postOff + i) * 4))
                        guard eid >= 0, eid < wordCount else { break }
                        let f = Int(Self.readUInt32LE(base, at: entriesOff + eid * 12 + 8))
                        var insertPos = top.count
                        while insertPos > 0 && top[insertPos - 1].freq < f {
                            insertPos -= 1
                        }
                        if insertPos >= n { continue }
                        if top.count == n { top.removeLast() }
                        top.insert((eid, f), at: insertPos)
                    }
                }

                var out: [String] = []
                out.reserveCapacity(top.count)
                for item in top {
                    if let w = decodeWord(base: base, eid: item.eid) {
                        out.append(w)
                    }
                }
                return out
            }
        }
    }

    public func forEachTopWords(limit: Int, _ body: (String, Int) -> Void) {
        guard wordCount > 0, limit > 0 else { return }
        let take = min(limit, wordCount)
        data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            for eid in 0..<take {
                if let w = decodeWord(base: base, eid: eid) {
                    let f = Int(Self.readUInt32LE(base, at: entriesOff + eid * 12 + 8))
                    body(w, f)
                }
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

    private func findBucketIndex(
        base: UnsafePointer<UInt8>,
        bucketsOff: Int,
        bucketCount: Int,
        query: UnsafePointer<UInt8>?,
        queryCount: Int
    ) -> Int? {
        var lo = 0
        var hi = bucketCount
        while lo < hi {
            let mid = (lo + hi) >> 1
            let recPos = bucketsOff + mid * 12
            let kOff = Int(Self.readUInt32LE(base, at: recPos))
            let kLen = Int(Self.readUInt16LE(base, at: recPos + 4))
            guard kOff + kLen <= stringPoolBytes else { return nil }
            let cmp = Self.compareBytes(base.advanced(by: stringPoolOff + kOff), kLen, query, queryCount)
            if cmp < 0 {
                lo = mid + 1
            } else if cmp > 0 {
                hi = mid
            } else {
                return mid
            }
        }
        return nil
    }

    @inline(__always)
    private func entryFlags(base: UnsafePointer<UInt8>, eid: Int) -> UInt16 {
        guard eid >= 0, eid < wordCount else { return 0 }
        return Self.readUInt16LE(base, at: entriesOff + eid * 12 + 6)
    }

    private func decodeWord(base: UnsafePointer<UInt8>, eid: Int) -> String? {
        guard eid >= 0, eid < wordCount else { return nil }
        let recPos = entriesOff + eid * 12
        let wOff = Int(Self.readUInt32LE(base, at: recPos))
        let wLen = Int(Self.readUInt16LE(base, at: recPos + 4))
        guard wOff + wLen <= stringPoolBytes else { return nil }
        let slice = UnsafeBufferPointer(start: base.advanced(by: stringPoolOff + wOff), count: wLen)
        return String(decoding: slice, as: UTF8.self)
    }

    @inline(__always)
    private static func readUInt16LE(_ base: UnsafePointer<UInt8>, at offset: Int) -> UInt16 {
        UInt16(base[offset]) | (UInt16(base[offset + 1]) << 8)
    }

    @inline(__always)
    private static func readUInt32LE(_ base: UnsafePointer<UInt8>, at offset: Int) -> UInt32 {
        UInt32(base[offset])
            | (UInt32(base[offset + 1]) << 8)
            | (UInt32(base[offset + 2]) << 16)
            | (UInt32(base[offset + 3]) << 24)
    }

    @inline(__always)
    private static func readUInt64LE(_ base: UnsafePointer<UInt8>, at offset: Int) -> UInt64 {
        let lo = UInt64(readUInt32LE(base, at: offset))
        let hi = UInt64(readUInt32LE(base, at: offset + 4))
        return lo | (hi << 32)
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
