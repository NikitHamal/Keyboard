import Foundation

/// A single ranked candidate `(word, score, kind)`.
public struct TlmRankedEntry: Equatable, Sendable {
    public let word: String
    public let score: Double
    public let kind: String

    public init(word: String, score: Double, kind: String) {
        self.word = word
        self.score = score
        self.kind = kind
    }
}

public typealias TlmRanked = [TlmRankedEntry]

public enum TlmPrefixTableError: Error, CustomStringConvertible {
    case truncated
    case fingerprintMismatch(expected: UInt64, actual: UInt64)
    case invalidEntryCount(Int)
    case checksumMismatch(expected: UInt32, actual: UInt32)
    case invalidUTF8

    public var description: String {
        switch self {
        case .truncated:
            return "Truncated prefix table"
        case .fingerprintMismatch(let expected, let actual):
            return "Prefix rankings are for a different model (expected \(expected), got \(actual))"
        case .invalidEntryCount(let count):
            return "Invalid prefix table entry count: \(count)"
        case .checksumMismatch(let expected, let actual):
            return "Invalid prefix table checksum (expected \(expected), got \(actual))"
        case .invalidUTF8:
            return "Invalid UTF-8 string in prefix table"
        }
    }
}

/// Precomputed word rankings backed by memory-mapped `prefixes.bin`.
/// Sentence context, agreement, and Padayog joining still run at the caret.
public final class TlmPrefixTable {
    /// Bump the initial byte when `rankWord` scoring rules change, matching `TlmPrefixTable.Fingerprint`.
    public struct Fingerprint {
        private var crc = TlmCRC32()

        public init() {
            crc.update(3)
        }

        public var value: UInt64 {
            UInt64(crc.value)
        }

        public mutating func add(_ data: Data) {
            crc.update(data)
        }
    }

    private let data: Data
    private let offsets: [String: Int]
    public let fingerprint: UInt64

    public var count: Int { offsets.count }

    /// Loads and validates a memory-mapped `prefixes.bin` buffer against `fingerprint`.
    public convenience init(data: Data, fingerprint: UInt64) throws {
        try self.init(data: data, expectedFingerprint: fingerprint, verifyChecksum: true)
    }

    /// Loads a memory-mapped `prefixes.bin` buffer. When `verifyChecksum` is false (immutable signed
    /// app bundle), skips the full-file CRC32 scan while still validating all entry offsets and bounds.
    public init(data: Data, expectedFingerprint: UInt64?, verifyChecksum: Bool = true) throws {
        self.data = data
        guard data.count >= 16 else { throw TlmPrefixTableError.truncated }

        var index: [String: Int] = [:]
        var parsedFingerprint: UInt64 = 0
        try data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else {
                throw TlmPrefixTableError.truncated
            }
            let total = raw.count
            var pos = 0

            func readUInt16BE() throws -> UInt16 {
                guard pos + 2 <= total else { throw TlmPrefixTableError.truncated }
                let v = (UInt16(base[pos]) << 8) | UInt16(base[pos + 1])
                pos += 2
                return v
            }

            func readInt32BE() throws -> Int32 {
                guard pos + 4 <= total else { throw TlmPrefixTableError.truncated }
                let v = (UInt32(base[pos]) << 24)
                    | (UInt32(base[pos + 1]) << 16)
                    | (UInt32(base[pos + 2]) << 8)
                    | UInt32(base[pos + 3])
                pos += 4
                return Int32(bitPattern: v)
            }

            func readInt64BE() throws -> Int64 {
                guard pos + 8 <= total else { throw TlmPrefixTableError.truncated }
                var v: UInt64 = 0
                for i in 0..<8 {
                    v = (v << 8) | UInt64(base[pos + i])
                }
                pos += 8
                return Int64(bitPattern: v)
            }

            func readUTF() throws -> String {
                let len = Int(try readUInt16BE())
                guard pos + len <= total else { throw TlmPrefixTableError.truncated }
                let slice = UnsafeBufferPointer(start: base.advanced(by: pos), count: len)
                pos += len
                guard let s = String(bytes: slice, encoding: .utf8) else {
                    throw TlmPrefixTableError.invalidUTF8
                }
                return s
            }

            let fileFp = UInt64(bitPattern: try readInt64BE())
            if let expected = expectedFingerprint {
                guard fileFp == expected else {
                    throw TlmPrefixTableError.fingerprintMismatch(expected: expected, actual: fileFp)
                }
            }
            parsedFingerprint = fileFp

            let count = Int(try readInt32BE())
            guard (1...100_000).contains(count) else {
                throw TlmPrefixTableError.invalidEntryCount(count)
            }

            index.reserveCapacity(count)
            for _ in 0..<count {
                let key = try readUTF()
                let length = Int(try readUInt16BE())
                index[key] = pos
                guard pos + length <= total else { throw TlmPrefixTableError.truncated }
                pos += length
            }

            guard total - pos == 4 else { throw TlmPrefixTableError.truncated }
            let storedCrc = UInt32(bitPattern: try readInt32BE())
            if verifyChecksum {
                var crc = TlmCRC32()
                crc.update(base, count: total - 4)
                let expectedCrc = crc.value
                guard storedCrc == expectedCrc else {
                    throw TlmPrefixTableError.checksumMismatch(expected: expectedCrc, actual: storedCrc)
                }
            }
        }

        self.fingerprint = parsedFingerprint
        self.offsets = index
    }

    public convenience init(contentsOf url: URL, fingerprint: UInt64) throws {
        let mapped = try Data(contentsOf: url, options: .mappedIfSafe)
        try self.init(data: mapped, fingerprint: fingerprint)
    }

    public func lookup(key: String, sent: Bool) -> TlmRanked? {
        guard let startOffset = offsets[key] else { return nil }
        return data.withUnsafeBytes { raw -> TlmRanked? in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return nil }
            let total = raw.count
            var pos = startOffset

            func readUInt8() -> UInt8? {
                guard pos + 1 <= total else { return nil }
                let v = base[pos]
                pos += 1
                return v
            }

            func readUInt16BE() -> UInt16? {
                guard pos + 2 <= total else { return nil }
                let v = (UInt16(base[pos]) << 8) | UInt16(base[pos + 1])
                pos += 2
                return v
            }

            func readDoubleBE() -> Double? {
                guard pos + 8 <= total else { return nil }
                var bits: UInt64 = 0
                for i in 0..<8 {
                    bits = (bits << 8) | UInt64(base[pos + i])
                }
                pos += 8
                return Double(bitPattern: bits)
            }

            func readUTF() -> String? {
                guard let lenU16 = readUInt16BE() else { return nil }
                let len = Int(lenU16)
                guard pos + len <= total else { return nil }
                let slice = UnsafeBufferPointer(start: base.advanced(by: pos), count: len)
                pos += len
                return String(bytes: slice, encoding: .utf8)
            }

            func readRank() -> TlmRanked? {
                guard let nU8 = readUInt8() else { return nil }
                let n = Int(nU8)
                var list: TlmRanked = []
                list.reserveCapacity(n)
                for _ in 0..<n {
                    guard let w = readUTF(), let sc = readDoubleBE(), let k = readUTF() else {
                        return nil
                    }
                    list.append(TlmRankedEntry(word: w, score: sc, kind: k))
                }
                return list
            }

            guard let sepByte = readUInt8() else { return nil }
            let separate = sepByte != 0
            guard let single = readRank() else { return nil }
            if sent && separate {
                return readRank()
            }
            return single
        }
    }
}
