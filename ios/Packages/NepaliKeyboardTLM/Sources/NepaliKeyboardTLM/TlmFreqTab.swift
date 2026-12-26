import Foundation

public enum TlmFreqTabError: Error, CustomStringConvertible, Equatable {
    case invalidHeader
    case damaged

    public var description: String {
        switch self {
        case .invalidHeader:
            return "not a frequency table"
        case .damaged:
            return "damaged frequency table"
        }
    }
}

/// Memory-mapped binary fuse filter for `freq_ne.bin` (`v11` spelling frequencies).
/// Mirrors `TlmFreqTab.kt` and `model/freqtab.py`: 16-bit slots XOR to
/// `(12-bit fingerprint, 4-bit log-spaced count level)`. Lookups allocate nothing
/// and read directly from the backing `Data` (`.mappedIfSafe` on iOS).
public final class TlmFreqTab: @unchecked Sendable {
    private static let magic: UInt32 = 0x3146_4c54 // "TLF1" little-endian
    private static let headerBytes = 28

    private let data: Data
    private let seed: UInt32
    private let segLen: Int
    private let segs: UInt64
    private let base: Double
    private let step: Double

    public init(data: Data) throws {
        guard data.count > Self.headerBytes else {
            throw TlmFreqTabError.invalidHeader
        }
        var magicVal: UInt32 = 0
        var seedVal: UInt32 = 0
        var segLenVal: UInt32 = 0
        var segsVal: UInt32 = 0
        var baseBits: UInt32 = 0
        var stepBits: UInt32 = 0

        data.withUnsafeBytes { raw in
            guard let ptr = raw.baseAddress else { return }
            func readU32(_ offset: Int) -> UInt32 {
                var v: UInt32 = 0
                memcpy(&v, ptr.advanced(by: offset), 4)
                return UInt32(littleEndian: v)
            }
            magicVal = readU32(0)
            seedVal = readU32(4)
            // offset 8: word count (informational)
            segLenVal = readU32(12)
            segsVal = readU32(16)
            baseBits = readU32(20)
            stepBits = readU32(24)
        }

        guard magicVal == Self.magic else {
            throw TlmFreqTabError.invalidHeader
        }
        let segLenInt = Int(segLenVal)
        let segsU64 = UInt64(segsVal)
        let bodyBytes = data.count - Self.headerBytes
        guard segLenInt > 0,
              (segLenInt & (segLenInt - 1)) == 0,
              bodyBytes % 2 == 0,
              UInt64(bodyBytes / 2) == (segsU64 + 2) * UInt64(segLenInt) else {
            throw TlmFreqTabError.damaged
        }

        self.data = data
        self.seed = seedVal
        self.segLen = segLenInt
        self.segs = segsU64
        self.base = Double(Float(bitPattern: baseBits))
        self.step = Double(Float(bitPattern: stepBits))
    }

    @inline(__always)
    private static func mix(_ x: UInt32) -> UInt32 {
        var h = x ^ (x >> 16)
        h = h &* 0x85EB_CA6B
        h ^= h >> 13
        h = h &* 0xC2B2_AE35
        return h ^ (h >> 16)
    }

    /// `ln(count)`, or `Double.nan` when the spelling was never seen.
    public func logf(_ w: String) -> Double {
        var a: UInt32 = 0x811C_9DC5 ^ seed
        var b: UInt32 = 0x9E37_79B9 ^ seed
        for cu in w.utf16 {
            let c = UInt32(cu)
            a = (a ^ c) &* 16_777_619
            b = (b ^ c) &* 0x85EB_CA6B
            b ^= b >> 13
        }
        a = Self.mix(a)
        b = Self.mix(b)
        let m = segLen - 1
        let s = Int((UInt64(a) * segs) >> 32) * segLen
        let idx0 = s + (Int(b) & m)
        let idx1 = s + segLen + (Int((b >> 11) ^ a) & m)
        let idx2 = s + 2 * segLen + (Int(Self.mix(a ^ b)) & m)

        let x: UInt16 = data.withUnsafeBytes { raw in
            guard let ptr = raw.baseAddress else { return 0 }
            @inline(__always)
            func readSlot(_ slotIndex: Int) -> UInt16 {
                var v: UInt16 = 0
                memcpy(&v, ptr.advanced(by: Self.headerBytes + slotIndex * 2), 2)
                return UInt16(littleEndian: v)
            }
            return readSlot(idx0) ^ readSlot(idx1) ^ readSlot(idx2)
        }
        let level = x & 15
        if level != 0 && UInt32(x >> 4) == (Self.mix(a &+ b) >> 20) {
            return base + step * Double(level - 1)
        }
        return .nan
    }
}
