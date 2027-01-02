import Foundation

public enum Byk4Error: Error, CustomStringConvertible {
    case invalidFormat(String)

    public var description: String {
        switch self {
        case .invalidFormat(let msg): return "Byk4Error: \(msg)"
        }
    }
}

public enum Byk4DType: String, Sendable {
    case q4B128 = "q4_b128"
    case q8_0 = "q8_0"
    case fp16 = "fp16"

    public var blockSize: Int {
        switch self {
        case .q4B128: return 128
        case .q8_0: return 32
        case .fp16: return 1
        }
    }

    public var blockBytes: Int {
        switch self {
        case .q4B128: return 66
        case .q8_0: return 34
        case .fp16: return 2
        }
    }

    public func expectedNbytes(_ nElems: Int) -> Int {
        let nBlocks = (nElems + blockSize - 1) / blockSize
        return nBlocks * blockBytes
    }
}

public enum ByakaranGateMode: String, Sendable {
    case weighted = "weighted"
    case sentOnly = "sent_only"
    case andDecode = "and_decode"
    case orDecode = "or_decode"
    case spanTagger1Pass = "span_tagger_1pass"
}

public struct ByakaranGatePolicy: Equatable, Sendable {
    public let mode: ByakaranGateMode
    public let sentThreshold: Float
    public let maxTokThreshold: Float?
    public let weight: Float?
    public let spanMargin: Float?
    public let maxSpanTokens: Int?
    public let passes: Int?

    public init(
        mode: ByakaranGateMode,
        sentThreshold: Float,
        maxTokThreshold: Float? = nil,
        weight: Float? = nil,
        spanMargin: Float? = nil,
        maxSpanTokens: Int? = nil,
        passes: Int? = nil
    ) {
        self.mode = mode
        self.sentThreshold = sentThreshold
        self.maxTokThreshold = maxTokThreshold
        self.weight = weight
        self.spanMargin = spanMargin
        self.maxSpanTokens = maxSpanTokens
        self.passes = passes
    }

    public func shouldDecode(sentProb: Float, maxTokProb: Float) -> Bool {
        switch mode {
        case .sentOnly, .spanTagger1Pass:
            return sentProb >= sentThreshold
        case .andDecode:
            return sentProb >= sentThreshold && maxTokProb >= (maxTokThreshold ?? 0.0)
        case .orDecode:
            return sentProb >= sentThreshold || maxTokProb >= (maxTokThreshold ?? 1.0)
        case .weighted:
            let w = weight ?? 0.5
            return w * sentProb + (1.0 - w) * maxTokProb >= sentThreshold
        }
    }
}

public enum ByakaranPreset: String, CaseIterable, Identifiable, Sendable {
    case balanced = "balanced"
    case highPrec90 = "high_prec_90"
    case strict95 = "strict_95"
    case ultraSafe97 = "ultra_safe_97"
    case maxSafe98 = "max_safe_98"

    public var id: String { rawValue }

    public var displayName: String {
        switch self {
        case .balanced: return "Balanced"
        case .highPrec90: return "High Precision"
        case .strict95: return "Strict (95%)"
        case .ultraSafe97: return "Ultra Safe (97%)"
        case .maxSafe98: return "Max Safe (98%)"
        }
    }

    public var summary: String {
        switch self {
        case .balanced: return "Recommended everyday spelling & grammar fixes"
        case .highPrec90: return "Higher precision with fewer optional edits"
        case .strict95: return "Conservative edits for formal Nepali writing"
        case .ultraSafe97: return "Only high-confidence corrections"
        case .maxSafe98: return "Maximum safety, minimal edits"
        }
    }
}

public struct ByakaranConfig: Codable, Equatable, Sendable {
    public let vocabSize: Int
    public let d: Int
    public let nEnc: Int
    public let nDec: Int
    public let nHeads: Int
    public let nKvHeads: Int
    public let ff: Int
    public let dDecFf: Int
    public let maxLen: Int
    public let padId: Int
    public let bosId: Int
    public let eosId: Int

    public var headDim: Int { d / nHeads }
    public var kvDim: Int { nKvHeads * headDim }

    enum CodingKeys: String, CodingKey {
        case vocabSize = "vocab_size"
        case d
        case dModel = "d_model"
        case nEnc = "n_enc"
        case nDec = "n_dec"
        case nHeads = "n_heads"
        case nKvHeads = "n_kv_heads"
        case ff
        case dFf = "d_ff"
        case dDecFf = "d_dec_ff"
        case maxLen = "max_len"
        case padId = "pad_id"
        case bosId = "bos_id"
        case eosId = "eos_id"
    }

    public init(
        vocabSize: Int,
        d: Int,
        nEnc: Int,
        nDec: Int,
        nHeads: Int,
        nKvHeads: Int,
        ff: Int,
        maxLen: Int,
        padId: Int,
        bosId: Int,
        eosId: Int,
        dDecFf: Int? = nil
    ) {
        self.vocabSize = vocabSize
        self.d = d
        self.nEnc = nEnc
        self.nDec = nDec
        self.nHeads = nHeads
        self.nKvHeads = nKvHeads
        self.ff = ff
        self.dDecFf = dDecFf ?? ff
        self.maxLen = maxLen
        self.padId = padId
        self.bosId = bosId
        self.eosId = eosId
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        vocabSize = try c.decode(Int.self, forKey: .vocabSize)
        if let dm = try c.decodeIfPresent(Int.self, forKey: .dModel) {
            d = dm
        } else if let dv = try c.decodeIfPresent(Int.self, forKey: .d) {
            d = dv
        } else {
            throw Byk4Error.invalidFormat("Missing config 'd' / 'd_model'")
        }
        nEnc = try c.decode(Int.self, forKey: .nEnc)
        nDec = try c.decode(Int.self, forKey: .nDec)
        nHeads = try c.decode(Int.self, forKey: .nHeads)
        nKvHeads = try c.decode(Int.self, forKey: .nKvHeads)
        if let df = try c.decodeIfPresent(Int.self, forKey: .dFf) {
            ff = df
        } else if let fv = try c.decodeIfPresent(Int.self, forKey: .ff) {
            ff = fv
        } else {
            throw Byk4Error.invalidFormat("Missing config 'ff' / 'd_ff'")
        }
        dDecFf = (try c.decodeIfPresent(Int.self, forKey: .dDecFf)) ?? ff
        maxLen = try c.decode(Int.self, forKey: .maxLen)
        padId = try c.decode(Int.self, forKey: .padId)
        bosId = try c.decode(Int.self, forKey: .bosId)
        eosId = try c.decode(Int.self, forKey: .eosId)
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(vocabSize, forKey: .vocabSize)
        try c.encode(d, forKey: .d)
        try c.encode(nEnc, forKey: .nEnc)
        try c.encode(nDec, forKey: .nDec)
        try c.encode(nHeads, forKey: .nHeads)
        try c.encode(nKvHeads, forKey: .nKvHeads)
        try c.encode(ff, forKey: .ff)
        if dDecFf != ff {
            try c.encode(dDecFf, forKey: .dDecFf)
        }
        try c.encode(maxLen, forKey: .maxLen)
        try c.encode(padId, forKey: .padId)
        try c.encode(bosId, forKey: .bosId)
        try c.encode(eosId, forKey: .eosId)
    }

    public func validate() throws {
        guard vocabSize > 0, d > 0, nHeads > 0, nKvHeads > 0, ff > 0, dDecFf > 0 else {
            throw Byk4Error.invalidFormat("Config dimensions must be positive")
        }
        guard d % nHeads == 0, nHeads % nKvHeads == 0, headDim % 2 == 0 else {
            throw Byk4Error.invalidFormat("Invalid head dimensions for RoPE/GQA")
        }
    }
}

public struct Byk4TensorMeta: Sendable {
    public let name: String
    public let shape: [Int]
    public let dtype: Byk4DType
    public let blockSize: Int
    public let offset: Int
    public let nbytes: Int
}

public struct Byk4Header: Sendable {
    public let format: String
    public let formatVersion: Int
    public let arch: String?
    public let modelVersion: String
    public let embQuant: Byk4DType
    public let config: ByakaranConfig
    public let gatePolicy: ByakaranGatePolicy
    public let gatePresets: [String: ByakaranGatePolicy]
    public let tensors: [Byk4TensorMeta]
}

public enum Byk4Quant {
    public static func f16ToF32(_ bits: UInt16) -> Float {
        let sign = UInt32(bits & 0x8000) << 16
        let exp = Int((bits >> 10) & 0x1F)
        let frac = UInt32(bits & 0x03FF)
        let f32Bits: UInt32
        if exp == 0 {
            if frac == 0 {
                f32Bits = sign
            } else {
                var m = frac
                var e = -14
                while (m & 0x0400) == 0 {
                    m <<= 1
                    e -= 1
                }
                m &= 0x03FF
                f32Bits = sign | (UInt32(e + 127) << 23) | (m << 13)
            }
        } else if exp == 0x1F {
            f32Bits = sign | 0x7F800000 | (frac << 13)
        } else {
            f32Bits = sign | (UInt32(exp + 112) << 23) | (frac << 13)
        }
        return Float(bitPattern: f32Bits)
    }

    public static func f32ToF16(_ value: Float) -> UInt16 {
        let bits = value.bitPattern
        let sign = UInt16((bits >> 16) & 0x8000)
        let exp = Int((bits >> 23) & 0xFF)
        let frac = bits & 0x007FFFFF
        if exp == 0xFF {
            if frac == 0 { return sign | 0x7C00 }
            return sign | 0x7C00 | UInt16(max(frac >> 13, 1))
        }
        let unbiased = exp - 127
        if unbiased > 15 { return sign | 0x7C00 }
        if unbiased < -24 { return sign }
        if unbiased < -14 {
            let mant = frac | 0x00800000
            let shift = (-14 - unbiased) + 13
            let rounded = (mant + (1 << (shift - 1))) >> shift
            return sign | UInt16(rounded)
        }
        let exp16 = UInt16((unbiased + 15) << 10)
        let roundBit: UInt32 = 1 << 12
        let lsb = (frac >> 13) & 1
        let rem = frac & 0x1FFF
        var frac16 = frac >> 13
        if rem > roundBit || (rem == roundBit && lsb == 1) {
            frac16 += 1
            if frac16 == 0x0400 {
                return sign | (exp16 + 0x0400)
            }
        }
        return sign | exp16 | UInt16(frac16)
    }

    @inline(__always)
    static func readF16Le(_ ptr: UnsafePointer<UInt8>, _ off: Int) -> Float {
        let lo = UInt16(ptr[off])
        let hi = UInt16(ptr[off + 1]) << 8
        return f16ToF32(lo | hi)
    }

    public static func dequantFp16(_ data: Data, baseOffset: Int, count: Int) -> [Float] {
        var out = [Float](repeating: 0, count: count)
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            let ptr = base.advanced(by: baseOffset)
            for i in 0..<count {
                out[i] = readF16Le(ptr, i * 2)
            }
        }
        return out
    }

    public static func dequantQ8_0(_ data: Data, baseOffset: Int, count: Int) -> [Float] {
        var out = [Float](repeating: 0, count: count)
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            var off = baseOffset
            var pos = 0
            while pos < count {
                let scale = readF16Le(base, off)
                let take = min(count - pos, 32)
                let qBase = off + 2
                for j in 0..<take {
                    out[pos + j] = Float(Int8(bitPattern: base[qBase + j])) * scale
                }
                off += 34
                pos += take
            }
        }
        return out
    }

    public static func dequantQ4B128(_ data: Data, baseOffset: Int, count: Int) -> [Float] {
        var out = [Float](repeating: 0, count: count)
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            var off = baseOffset
            var pos = 0
            while pos < count {
                let scale = readF16Le(base, off)
                let take = min(count - pos, 128)
                let pBase = off + 2
                var produced = 0
                for j in 0..<64 {
                    if produced >= take { break }
                    let b = Int(base[pBase + j])
                    out[pos + produced] = Float((b & 0x0F) - 8) * scale
                    produced += 1
                    if produced >= take { break }
                    out[pos + produced] = Float(((b >> 4) & 0x0F) - 8) * scale
                    produced += 1
                }
                off += 66
                pos += take
            }
        }
        return out
    }

    public static func dequantTensor(_ data: Data, baseOffset: Int, dtype: Byk4DType, count: Int) -> [Float] {
        switch dtype {
        case .fp16: return dequantFp16(data, baseOffset: baseOffset, count: count)
        case .q8_0: return dequantQ8_0(data, baseOffset: baseOffset, count: count)
        case .q4B128: return dequantQ4B128(data, baseOffset: baseOffset, count: count)
        }
    }

    public static func embedRow(
        data: Data,
        wBaseOffset: Int,
        dtype: Byk4DType,
        rowIdx: Int,
        cols: Int,
        out: inout [Float],
        outOff: Int = 0
    ) {
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            switch dtype {
            case .q8_0:
                if cols % 32 == 0 {
                    let nBlocks = cols / 32
                    var blkOff = wBaseOffset + rowIdx * nBlocks * 34
                    var dst = outOff
                    for _ in 0..<nBlocks {
                        let scale = readF16Le(base, blkOff)
                        let qBase = blkOff + 2
                        for j in 0..<32 {
                            out[dst + j] = Float(Int8(bitPattern: base[qBase + j])) * scale
                        }
                        blkOff += 34
                        dst += 32
                    }
                } else {
                    let rowStart = rowIdx * cols
                    for c in 0..<cols {
                        let idx = rowStart + c
                        let blkOff = wBaseOffset + (idx / 32) * 34
                        let scale = readF16Le(base, blkOff)
                        out[outOff + c] = Float(Int8(bitPattern: base[blkOff + 2 + (idx % 32)])) * scale
                    }
                }
            case .q4B128:
                if cols % 128 == 0 {
                    let nBlocks = cols / 128
                    var blkOff = wBaseOffset + rowIdx * nBlocks * 66
                    var dst = outOff
                    for _ in 0..<nBlocks {
                        let scale = readF16Le(base, blkOff)
                        let pBase = blkOff + 2
                        for j in 0..<64 {
                            let b = Int(base[pBase + j])
                            out[dst + 2 * j] = Float((b & 0x0F) - 8) * scale
                            out[dst + 2 * j + 1] = Float(((b >> 4) & 0x0F) - 8) * scale
                        }
                        blkOff += 66
                        dst += 128
                    }
                } else {
                    let rowStart = rowIdx * cols
                    for c in 0..<cols {
                        let idx = rowStart + c
                        let blkOff = wBaseOffset + (idx / 128) * 66
                        let lane = idx % 128
                        let scale = readF16Le(base, blkOff)
                        let b = Int(base[blkOff + 2 + (lane >> 1)])
                        let nib = (lane & 1) == 0 ? (b & 0x0F) : ((b >> 4) & 0x0F)
                        out[outOff + c] = Float(nib - 8) * scale
                    }
                }
            case .fp16:
                var off = wBaseOffset + rowIdx * cols * 2
                for c in 0..<cols {
                    out[outOff + c] = readF16Le(base, off)
                    off += 2
                }
            }
        }
    }

    public static func matvec(
        data: Data,
        wBaseOffset: Int,
        dtype: Byk4DType,
        rows: Int,
        cols: Int,
        x: [Float],
        xOff: Int = 0,
        out: inout [Float],
        outOff: Int = 0
    ) {
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            switch dtype {
            case .q4B128:
                if cols % 128 == 0 {
                    let nBlocks = cols / 128
                    let rowBytes = nBlocks * 66
                    for r in 0..<rows {
                        var blkOff = wBaseOffset + r * rowBytes
                        var xb = xOff
                        var sum: Float = 0
                        for _ in 0..<nBlocks {
                            let scale = readF16Le(base, blkOff)
                            let pBase = blkOff + 2
                            var acc: Float = 0
                            for j in 0..<64 {
                                let b = Int(base[pBase + j])
                                acc += Float((b & 0x0F) - 8) * x[xb + 2 * j]
                                acc += Float(((b >> 4) & 0x0F) - 8) * x[xb + 2 * j + 1]
                            }
                            sum += acc * scale
                            blkOff += 66
                            xb += 128
                        }
                        out[outOff + r] = sum
                    }
                } else {
                    for r in 0..<rows {
                        let rowStart = r * cols
                        var sum: Float = 0
                        for c in 0..<cols {
                            let idx = rowStart + c
                            let blkOff = wBaseOffset + (idx / 128) * 66
                            let lane = idx % 128
                            let scale = readF16Le(base, blkOff)
                            let b = Int(base[blkOff + 2 + (lane >> 1)])
                            let nib = (lane & 1) == 0 ? (b & 0x0F) : ((b >> 4) & 0x0F)
                            sum += Float(nib - 8) * scale * x[xOff + c]
                        }
                        out[outOff + r] = sum
                    }
                }
            case .q8_0:
                if cols % 32 == 0 {
                    let nBlocks = cols / 32
                    let rowBytes = nBlocks * 34
                    for r in 0..<rows {
                        var blkOff = wBaseOffset + r * rowBytes
                        var xb = xOff
                        var sum: Float = 0
                        for _ in 0..<nBlocks {
                            let scale = readF16Le(base, blkOff)
                            let qBase = blkOff + 2
                            var acc: Float = 0
                            for j in 0..<32 {
                                acc += Float(Int8(bitPattern: base[qBase + j])) * x[xb + j]
                            }
                            sum += acc * scale
                            blkOff += 34
                            xb += 32
                        }
                        out[outOff + r] = sum
                    }
                } else {
                    for r in 0..<rows {
                        let rowStart = r * cols
                        var sum: Float = 0
                        for c in 0..<cols {
                            let idx = rowStart + c
                            let blkOff = wBaseOffset + (idx / 32) * 34
                            let scale = readF16Le(base, blkOff)
                            sum += Float(Int8(bitPattern: base[blkOff + 2 + (idx % 32)])) * scale * x[xOff + c]
                        }
                        out[outOff + r] = sum
                    }
                }
            case .fp16:
                for r in 0..<rows {
                    var off = wBaseOffset + r * cols * 2
                    var sum: Float = 0
                    for c in 0..<cols {
                        sum += readF16Le(base, off) * x[xOff + c]
                        off += 2
                    }
                    out[outOff + r] = sum
                }
            }
        }
    }

    public static func quantizeFp16(_ values: [Float]) -> Data {
        var bytes = [UInt8](repeating: 0, count: values.count * 2)
        for i in 0..<values.count {
            let h = f32ToF16(values[i])
            bytes[2 * i] = UInt8(h & 0xFF)
            bytes[2 * i + 1] = UInt8((h >> 8) & 0xFF)
        }
        return Data(bytes)
    }

    public static func quantizeQ8_0(_ values: [Float]) -> Data {
        let nBlocks = (values.count + 31) / 32
        var bytes = [UInt8](repeating: 0, count: nBlocks * 34)
        for b in 0..<nBlocks {
            let start = b * 32
            let end = min(start + 32, values.count)
            var maxAbs: Float = 0
            for i in start..<end { maxAbs = max(maxAbs, abs(values[i])) }
            let scale = maxAbs > 0 ? maxAbs / 127.0 : 0
            let h = f32ToF16(scale)
            let eff = f16ToF32(h)
            let off = b * 34
            bytes[off] = UInt8(h & 0xFF)
            bytes[off + 1] = UInt8((h >> 8) & 0xFF)
            for j in 0..<32 {
                let v = (start + j < values.count) ? values[start + j] : 0
                let q = eff > 0 ? max(-127, min(127, Int((v / eff).rounded()))) : 0
                bytes[off + 2 + j] = UInt8(bitPattern: Int8(q))
            }
        }
        return Data(bytes)
    }

    public static func quantizeQ4B128(_ values: [Float]) -> Data {
        let nBlocks = (values.count + 127) / 128
        var bytes = [UInt8](repeating: 0, count: nBlocks * 66)
        for b in 0..<nBlocks {
            let start = b * 128
            let end = min(start + 128, values.count)
            var maxAbs: Float = 0
            for i in start..<end { maxAbs = max(maxAbs, abs(values[i])) }
            let scale = maxAbs > 0 ? maxAbs / 7.0 : 0
            let h = f32ToF16(scale)
            let eff = f16ToF32(h)
            let off = b * 66
            bytes[off] = UInt8(h & 0xFF)
            bytes[off + 1] = UInt8((h >> 8) & 0xFF)
            for j in 0..<64 {
                let v0 = (start + 2 * j < values.count) ? values[start + 2 * j] : 0
                let v1 = (start + 2 * j + 1 < values.count) ? values[start + 2 * j + 1] : 0
                let q0 = eff > 0 ? max(-8, min(7, Int((v0 / eff).rounded()))) + 8 : 8
                let q1 = eff > 0 ? max(-8, min(7, Int((v1 / eff).rounded()))) + 8 : 8
                bytes[off + 2 + j] = UInt8((q0 & 0x0F) | ((q1 & 0x0F) << 4))
            }
        }
        return Data(bytes)
    }
}

public final class Byk4File: @unchecked Sendable {
    public static let magic: [UInt8] = [0x42, 0x59, 0x4B, 0x34] // "BYK4"
    public static let formatVersion: UInt32 = 1
    public static let formatVersionV1: UInt32 = 1
    public static let formatVersionV2: UInt32 = 2
    public static let formatNameV1 = "byakaran_q4_b128_v1"
    public static let formatNameV2 = "byakaran_span_q4_b128_v2"
    public static let alignment = 32

    public let header: Byk4Header
    public let payloadBaseOffset: Int
    public let data: Data
    private let tensorMap: [String: Byk4TensorMeta]

    private init(header: Byk4Header, payloadBaseOffset: Int, data: Data, tensorMap: [String: Byk4TensorMeta]) {
        self.header = header
        self.payloadBaseOffset = payloadBaseOffset
        self.data = data
        self.tensorMap = tensorMap
    }

    public func tensorMeta(_ name: String) -> Byk4TensorMeta? {
        tensorMap[name]
    }

    public func requireTensorMeta(_ name: String) throws -> Byk4TensorMeta {
        guard let meta = tensorMap[name] else {
            throw Byk4Error.invalidFormat("Missing tensor '\(name)'")
        }
        return meta
    }

    public func tensorBaseOffset(_ meta: Byk4TensorMeta) -> Int {
        payloadBaseOffset + meta.offset
    }

    public static func alignUp(_ value: Int, _ align: Int) -> Int {
        ((value + align - 1) / align) * align
    }

    public static func loadMapped(url: URL) throws -> Byk4File {
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        return try fromData(data)
    }

    public static func fromData(_ data: Data) throws -> Byk4File {
        guard data.count >= 12 else {
            throw Byk4Error.invalidFormat("File too short for BYK4 header")
        }
        if data[0] != magic[0] || data[1] != magic[1] || data[2] != magic[2] || data[3] != magic[3] {
            throw Byk4Error.invalidFormat("Invalid BYK4 magic")
        }
        let version = readU32Le(data, 4)
        guard version == formatVersionV1 || version == formatVersionV2 else {
            throw Byk4Error.invalidFormat("Unsupported BYK4 format version \(version)")
        }
        let headerLen = Int(readU32Le(data, 8))
        guard headerLen > 0, 12 + headerLen <= data.count else {
            throw Byk4Error.invalidFormat("Invalid BYK4 header length \(headerLen)")
        }
        let headerData = data.subdata(in: 12..<(12 + headerLen))
        let payloadBase = alignUp(12 + headerLen, alignment)
        guard payloadBase <= data.count else {
            throw Byk4Error.invalidFormat("Truncated BYK4 payload")
        }

        guard let root = try JSONSerialization.jsonObject(with: headerData) as? [String: Any] else {
            throw Byk4Error.invalidFormat("Header JSON is not an object")
        }
        let format = (root["format"] as? String) ?? ""
        if version == formatVersionV2 && format != formatNameV2 {
            throw Byk4Error.invalidFormat("Unsupported BYK4 v2 format '\(format)' (expected '\(formatNameV2)')")
        }
        let arch = root["arch"] as? String
        let modelVersion = (root["model_version"] as? String) ?? "v0.1"
        let embQuantStr = (root["emb_quant"] as? String) ?? "q8_0"
        guard let embQuant = Byk4DType(rawValue: embQuantStr) else {
            throw Byk4Error.invalidFormat("Unsupported emb_quant '\(embQuantStr)'")
        }

        guard let cfgObj = root["config"] else {
            throw Byk4Error.invalidFormat("Missing config in BYK4 header")
        }
        let cfgData = try JSONSerialization.data(withJSONObject: cfgObj)
        let config = try JSONDecoder().decode(ByakaranConfig.self, from: cfgData)
        try config.validate()

        let defaultMode: ByakaranGateMode = (version == formatVersionV2) ? .spanTagger1Pass : .sentOnly
        let gatePolicy = try parseGatePolicy(
            root["gate_policy"],
            defaultMode: defaultMode,
            defaultMaxSpanTokens: (version == formatVersionV2) ? 8 : nil,
            defaultPasses: (version == formatVersionV2) ? 1 : nil
        )
        var gatePresets: [String: ByakaranGatePolicy] = [:]
        if let presetsObj = root["gate_presets"] as? [String: Any] {
            for (k, v) in presetsObj {
                gatePresets[k] = try parseGatePolicy(
                    v,
                    defaultMode: gatePolicy.mode,
                    defaultMaxSpanTokens: gatePolicy.maxSpanTokens,
                    defaultPasses: gatePolicy.passes
                )
            }
        }

        guard let tensorsArr = root["tensors"] as? [[String: Any]] else {
            throw Byk4Error.invalidFormat("Missing tensors array in BYK4 header")
        }
        var tensors: [Byk4TensorMeta] = []
        var tensorMap: [String: Byk4TensorMeta] = [:]
        for item in tensorsArr {
            guard let name = item["name"] as? String,
                  let shapeNums = item["shape"] as? [NSNumber],
                  let dtypeStr = item["dtype"] as? String,
                  let dtype = Byk4DType(rawValue: dtypeStr),
                  let offset = (item["offset"] as? NSNumber)?.intValue,
                  let nbytes = (item["nbytes"] as? NSNumber)?.intValue else {
                throw Byk4Error.invalidFormat("Malformed tensor entry")
            }
            let blockSize = (item["block_size"] as? NSNumber)?.intValue ?? dtype.blockSize
            guard offset >= 0, nbytes >= 0, payloadBase + offset + nbytes <= data.count else {
                throw Byk4Error.invalidFormat("Tensor '\(name)' exceeds file size")
            }
            let meta = Byk4TensorMeta(
                name: name,
                shape: shapeNums.map { $0.intValue },
                dtype: dtype,
                blockSize: blockSize,
                offset: offset,
                nbytes: nbytes
            )
            tensors.append(meta)
            tensorMap[name] = meta
        }

        let header = Byk4Header(
            format: format,
            formatVersion: Int(version),
            arch: arch,
            modelVersion: modelVersion,
            embQuant: embQuant,
            config: config,
            gatePolicy: gatePolicy,
            gatePresets: gatePresets,
            tensors: tensors
        )
        return Byk4File(header: header, payloadBaseOffset: payloadBase, data: data, tensorMap: tensorMap)
    }

    private static func parseGatePolicy(
        _ raw: Any?,
        defaultMode: ByakaranGateMode,
        defaultMaxSpanTokens: Int?,
        defaultPasses: Int?
    ) throws -> ByakaranGatePolicy {
        guard let obj = raw as? [String: Any],
              let sentTh = (obj["sent_threshold"] as? NSNumber)?.floatValue else {
            throw Byk4Error.invalidFormat("Invalid gate_policy")
        }
        let mode: ByakaranGateMode
        if let modeStr = obj["mode"] as? String {
            guard let parsedMode = ByakaranGateMode(rawValue: modeStr) else {
                throw Byk4Error.invalidFormat("Unsupported gate mode '\(modeStr)'")
            }
            mode = parsedMode
        } else {
            mode = defaultMode
        }
        return ByakaranGatePolicy(
            mode: mode,
            sentThreshold: sentTh,
            maxTokThreshold: (obj["max_tok_threshold"] as? NSNumber)?.floatValue,
            weight: (obj["weight"] as? NSNumber)?.floatValue,
            spanMargin: (obj["span_margin"] as? NSNumber)?.floatValue,
            maxSpanTokens: (obj["max_span_tokens"] as? NSNumber)?.intValue ?? defaultMaxSpanTokens,
            passes: (obj["passes"] as? NSNumber)?.intValue ?? defaultPasses
        )
    }

    private static func readU32Le(_ data: Data, _ off: Int) -> UInt32 {
        UInt32(data[off])
            | (UInt32(data[off + 1]) << 8)
            | (UInt32(data[off + 2]) << 16)
            | (UInt32(data[off + 3]) << 24)
    }
}

public struct ByakaranCorrectionOptions: Sendable {
    public var preset: String?
    public var gateOverride: ByakaranGatePolicy?
    public var maxPasses: Int
    public var maxNewTokens: Int
    public var applyGuard: Bool
    public var verifyWordDiffs: Bool
    public var protectedWords: [String]
    public var minSpanErrProb: Float?
    public var minEditMargin: Float?
    public var maxSpanCopyProb: Float?

    public init(
        preset: String? = "balanced",
        gateOverride: ByakaranGatePolicy? = nil,
        maxPasses: Int = 1,
        maxNewTokens: Int = 110,
        applyGuard: Bool = true,
        verifyWordDiffs: Bool = true,
        protectedWords: [String] = [],
        minSpanErrProb: Float? = nil,
        minEditMargin: Float? = nil,
        maxSpanCopyProb: Float? = nil
    ) {
        self.preset = preset
        self.gateOverride = gateOverride
        self.maxPasses = maxPasses
        self.maxNewTokens = maxNewTokens
        self.applyGuard = applyGuard
        self.verifyWordDiffs = verifyWordDiffs
        self.protectedWords = protectedWords
        self.minSpanErrProb = minSpanErrProb
        self.minEditMargin = minEditMargin
        self.maxSpanCopyProb = maxSpanCopyProb
    }
}

public struct ByakaranIdResult: Sendable {
    public let outIds: [Int]
    public let sentProb: Float
    public let maxTokProb: Float
    public let tokErrProbs: [Float]
    public let stepPCopy: [Float]
    public let stepTop1Margin: [Float]
    public let earlyExit: Bool
    public let passes: Int
}

public struct ByakaranTextResult: Sendable {
    public let text: String
    public let sentProb: Float
    public let maxTokProb: Float
    public let earlyExit: Bool
    public let passes: Int
    public let diffReport: ByakaranWordDiffReport?
}

public struct ByakaranSpanEdit: Equatable, Sendable {
    public let op: Int
    public let start: Int
    public let end: Int

    public init(op: Int, start: Int, end: Int) {
        self.op = op
        self.start = start
        self.end = end
    }
}

/// Pure-Swift Byakaran v0.1 Transformer runtime supporting:
/// - `.byk4` v1: Copy-Gated Seq2Seq with Dual-Head Error Detector and optional 2-pass refinement.
/// - `.byk4` v2: Span-Only Encoder Tagger + Local Span Infill Micro-Decoder (1-pass).
public final class ByakaranModel: @unchecked Sendable {
    public static let defaultMaxSpanTokens = 8
    public static let defaultSpanMargin: Float = 2.0
    public static let tagKeep = 0
    public static let tagReplaceB = 1
    public static let tagReplaceI = 2
    public static let tagDelete = 3
    public static let tagInsertAfter = 4
    public static let numTags = 5

    public static let defaultV01GatePresets: [String: ByakaranGatePolicy] = [
        "balanced": ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.35),
        "high_prec_90": ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.8),
        "strict_95": ByakaranGatePolicy(mode: .weighted, sentThreshold: 0.96, maxTokThreshold: 0.96, weight: 0.5),
        "ultra_safe_97": ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.98),
        "max_safe_98": ByakaranGatePolicy(mode: .weighted, sentThreshold: 0.99, maxTokThreshold: 0.99, weight: 0.5),
    ]

    public static let defaultV2GatePresets: [String: ByakaranGatePolicy] = [
        "balanced": ByakaranGatePolicy(mode: .spanTagger1Pass, sentThreshold: 0.7, spanMargin: 2.0, maxSpanTokens: 8, passes: 1),
        "max_recall": ByakaranGatePolicy(mode: .spanTagger1Pass, sentThreshold: 0.6, spanMargin: 1.5, maxSpanTokens: 8, passes: 1),
        "high_prec_95": ByakaranGatePolicy(mode: .spanTagger1Pass, sentThreshold: 0.85, spanMargin: 3.0, maxSpanTokens: 8, passes: 1),
        "ultra_safe_97": ByakaranGatePolicy(mode: .spanTagger1Pass, sentThreshold: 0.92, spanMargin: 4.0, maxSpanTokens: 8, passes: 1),
    ]

    private static let v2PresetAliases: [String: String] = [
        "high_prec_90": "high_prec_95",
        "strict_95": "high_prec_95",
        "max_safe_98": "ultra_safe_97",
    ]

    private struct V1Heads {
        let tokErrHead: Fp16Linear
        let sentErr0: Fp16Linear
        let sentErr2: Fp16Linear
        let copyQ: Fp16Linear
        let copyK: Fp16Linear
        let copyGate: Fp16Linear
    }

    private struct V2Heads {
        let tagHead0: Fp16Linear
        let tagHead2: Fp16Linear
        let sentPoolQ: [Float]
        let sentErr0: Fp16Linear
        let sentErr2: Fp16Linear
        let spanProj: QuantWeight
        let spanProjBias: [Float]?
        let spanOpEmb: [Float]
        let spanNorm: [Float]
    }

    private struct QuantWeight {
        let baseOffset: Int
        let rows: Int
        let cols: Int
        let dtype: Byk4DType
    }

    private struct Fp16Linear {
        let weight: [Float]
        let bias: [Float]?
        let rows: Int
        let cols: Int

        func forward(_ x: [Float], xOff: Int = 0, out: inout [Float], outOff: Int = 0) {
            for r in 0..<rows {
                var sum: Float = bias?[r] ?? 0
                let rowOff = r * cols
                for c in 0..<cols {
                    sum += weight[rowOff + c] * x[xOff + c]
                }
                out[outOff + r] = sum
            }
        }
    }

    private struct EncLayer {
        let n1: [Float]
        let qProj: QuantWeight
        let kProj: QuantWeight
        let vProj: QuantWeight
        let oProj: QuantWeight
        let n2: [Float]
        let w12: QuantWeight
        let w3: QuantWeight
    }

    private struct DecLayer {
        let n1: [Float]
        let selfQ: QuantWeight
        let selfK: QuantWeight
        let selfV: QuantWeight
        let selfO: QuantWeight
        let n2: [Float]
        let crossQ: QuantWeight
        let crossK: QuantWeight
        let crossV: QuantWeight
        let crossO: QuantWeight
        let n3: [Float]
        let w12: QuantWeight
        let w3: QuantWeight
    }

    public let file: Byk4File
    private let tokEmb: QuantWeight
    private let encLayers: [EncLayer]
    private let encNorm: [Float]
    private let decLayers: [DecLayer]
    private let decNorm: [Float]
    private let invFreq: [Float]
    private let v1Heads: V1Heads?
    private let v2Heads: V2Heads?

    public var formatVersion: Int { file.header.formatVersion }
    public var isSpanV2: Bool { v2Heads != nil }

    private init(
        file: Byk4File,
        tokEmb: QuantWeight,
        encLayers: [EncLayer],
        encNorm: [Float],
        decLayers: [DecLayer],
        decNorm: [Float],
        invFreq: [Float],
        v1Heads: V1Heads?,
        v2Heads: V2Heads?
    ) {
        self.file = file
        self.tokEmb = tokEmb
        self.encLayers = encLayers
        self.encNorm = encNorm
        self.decLayers = decLayers
        self.decNorm = decNorm
        self.invFreq = invFreq
        self.v1Heads = v1Heads
        self.v2Heads = v2Heads
    }

    public static func loadMapped(url: URL) throws -> ByakaranModel {
        try fromFile(Byk4File.loadMapped(url: url))
    }

    public static func fromData(_ data: Data) throws -> ByakaranModel {
        try fromFile(Byk4File.fromData(data))
    }

    private static func fromFile(_ file: Byk4File) throws -> ByakaranModel {
        let cfg = file.header.config
        let d = cfg.d
        let kvDim = cfg.kvDim
        let ff = cfg.ff
        let decFf = cfg.dDecFf

        func loadQ(_ name: String, _ rows: Int, _ cols: Int, _ expected: Byk4DType? = nil) throws -> QuantWeight {
            let meta = try file.requireTensorMeta(name)
            guard meta.shape == [rows, cols] else {
                throw Byk4Error.invalidFormat("Tensor '\(name)' shape mismatch: expected [\(rows), \(cols)], got \(meta.shape)")
            }
            if let exp = expected, meta.dtype != exp {
                throw Byk4Error.invalidFormat("Tensor '\(name)' dtype mismatch: expected \(exp.rawValue), got \(meta.dtype.rawValue)")
            }
            let minBytes = meta.dtype.expectedNbytes(rows * cols)
            guard meta.nbytes >= minBytes else {
                throw Byk4Error.invalidFormat("Tensor '\(name)' nbytes (\(meta.nbytes)) < expected (\(minBytes))")
            }
            return QuantWeight(baseOffset: file.tensorBaseOffset(meta), rows: rows, cols: cols, dtype: meta.dtype)
        }

        func loadVec(_ name: String, _ len: Int) throws -> [Float] {
            let meta = try file.requireTensorMeta(name)
            let total = meta.shape.reduce(1, *)
            guard total == len else {
                throw Byk4Error.invalidFormat("Tensor '\(name)' shape mismatch: expected \(len) elems, got \(meta.shape)")
            }
            let minBytes = meta.dtype.expectedNbytes(len)
            guard meta.nbytes >= minBytes else {
                throw Byk4Error.invalidFormat("Tensor '\(name)' too short: \(meta.nbytes) < \(minBytes)")
            }
            return Byk4Quant.dequantTensor(file.data, baseOffset: file.tensorBaseOffset(meta), dtype: meta.dtype, count: len)
        }

        func loadLin(_ wName: String, _ bName: String?, _ expRows: Int?, _ expCols: Int) throws -> Fp16Linear {
            let meta = try file.requireTensorMeta(wName)
            guard meta.shape.count == 2, meta.shape[1] == expCols else {
                throw Byk4Error.invalidFormat("Linear '\(wName)' shape mismatch: expected [*, \(expCols)], got \(meta.shape)")
            }
            let rows = meta.shape[0]
            if let er = expRows, er != rows {
                throw Byk4Error.invalidFormat("Linear '\(wName)' rows mismatch: expected \(er), got \(rows)")
            }
            let nElems = rows * expCols
            let minBytes = meta.dtype.expectedNbytes(nElems)
            guard meta.nbytes >= minBytes else {
                throw Byk4Error.invalidFormat("Linear '\(wName)' too short: \(meta.nbytes) < \(minBytes)")
            }
            let w = Byk4Quant.dequantTensor(file.data, baseOffset: file.tensorBaseOffset(meta), dtype: meta.dtype, count: nElems)
            let b = try bName.map { try loadVec($0, rows) }
            return Fp16Linear(weight: w, bias: b, rows: rows, cols: expCols)
        }

        let tokEmb = try loadQ("tok_emb.weight", cfg.vocabSize, d)
        var encLayers: [EncLayer] = []
        for i in 0..<cfg.nEnc {
            let p = "enc_layers.\(i)"
            encLayers.append(EncLayer(
                n1: try loadVec("\(p).n1.weight", d),
                qProj: try loadQ("\(p).attn.q_proj.weight", d, d),
                kProj: try loadQ("\(p).attn.k_proj.weight", kvDim, d),
                vProj: try loadQ("\(p).attn.v_proj.weight", kvDim, d),
                oProj: try loadQ("\(p).attn.o_proj.weight", d, d),
                n2: try loadVec("\(p).n2.weight", d),
                w12: try loadQ("\(p).ffn.w12.weight", 2 * ff, d),
                w3: try loadQ("\(p).ffn.w3.weight", d, ff)
            ))
        }
        let encNorm = try loadVec("enc_norm.weight", d)

        var decLayers: [DecLayer] = []
        for i in 0..<cfg.nDec {
            let p = "dec_layers.\(i)"
            decLayers.append(DecLayer(
                n1: try loadVec("\(p).n1.weight", d),
                selfQ: try loadQ("\(p).self_attn.q_proj.weight", d, d),
                selfK: try loadQ("\(p).self_attn.k_proj.weight", kvDim, d),
                selfV: try loadQ("\(p).self_attn.v_proj.weight", kvDim, d),
                selfO: try loadQ("\(p).self_attn.o_proj.weight", d, d),
                n2: try loadVec("\(p).n2.weight", d),
                crossQ: try loadQ("\(p).cross_attn.q_proj.weight", d, d),
                crossK: try loadQ("\(p).cross_attn.k_proj.weight", kvDim, d),
                crossV: try loadQ("\(p).cross_attn.v_proj.weight", kvDim, d),
                crossO: try loadQ("\(p).cross_attn.o_proj.weight", d, d),
                n3: try loadVec("\(p).n3.weight", d),
                w12: try loadQ("\(p).ffn.w12.weight", 2 * decFf, d),
                w3: try loadQ("\(p).ffn.w3.weight", d, decFf)
            ))
        }
        let decNorm = try loadVec("dec_norm.weight", d)

        let half = cfg.headDim / 2
        var invFreq = [Float](repeating: 0, count: half)
        for i in 0..<half {
            invFreq[i] = Float(1.0 / pow(10000.0, Double(2 * i) / Double(cfg.headDim)))
        }

        if file.header.formatVersion == Int(Byk4File.formatVersionV2) {
            let tagHead0 = try loadLin("tag_head.0.weight", "tag_head.0.bias", nil, d)
            let tagHead2 = try loadLin("tag_head.2.weight", "tag_head.2.bias", numTags, tagHead0.rows)
            let sentPoolQ = try loadVec("sent_pool_q.weight", d)
            let sentErr0 = try loadLin("sent_err_head.0.weight", "sent_err_head.0.bias", nil, 2 * d)
            let sentErr2 = try loadLin("sent_err_head.2.weight", "sent_err_head.2.bias", 1, sentErr0.rows)
            let spanProj = try loadQ("span_proj.weight", d, 5 * d)
            let spanProjBias: [Float]? = file.tensorMeta("span_proj.bias") != nil
                ? try loadVec("span_proj.bias", d)
                : nil
            let spanOpEmb = try loadVec("span_op_emb.weight", numTags * d)
            let spanNorm = try loadVec("span_norm.weight", d)
            let v2Heads = V2Heads(
                tagHead0: tagHead0,
                tagHead2: tagHead2,
                sentPoolQ: sentPoolQ,
                sentErr0: sentErr0,
                sentErr2: sentErr2,
                spanProj: spanProj,
                spanProjBias: spanProjBias,
                spanOpEmb: spanOpEmb,
                spanNorm: spanNorm
            )
            return ByakaranModel(
                file: file,
                tokEmb: tokEmb,
                encLayers: encLayers,
                encNorm: encNorm,
                decLayers: decLayers,
                decNorm: decNorm,
                invFreq: invFreq,
                v1Heads: nil,
                v2Heads: v2Heads
            )
        }

        let tokErrHead = try loadLin("tok_err_head.weight", "tok_err_head.bias", 1, d)
        let sentErr0 = try loadLin("sent_err_head.0.weight", "sent_err_head.0.bias", nil, 3 * d)
        let sentErr2 = try loadLin("sent_err_head.2.weight", "sent_err_head.2.bias", 1, sentErr0.rows)
        let copyQ = try loadLin("copy_q.weight", nil, d, d)
        let copyK = try loadLin("copy_k.weight", nil, d, d)
        let copyGate = try loadLin("copy_gate.weight", "copy_gate.bias", 1, 2 * d)
        let v1Heads = V1Heads(
            tokErrHead: tokErrHead,
            sentErr0: sentErr0,
            sentErr2: sentErr2,
            copyQ: copyQ,
            copyK: copyK,
            copyGate: copyGate
        )

        return ByakaranModel(
            file: file,
            tokEmb: tokEmb,
            encLayers: encLayers,
            encNorm: encNorm,
            decLayers: decLayers,
            decNorm: decNorm,
            invFreq: invFreq,
            v1Heads: v1Heads,
            v2Heads: nil
        )
    }

    public func resolveGatePolicy(_ opts: ByakaranCorrectionOptions) -> ByakaranGatePolicy {
        if let ov = opts.gateOverride { return ov }
        if let preset = opts.preset {
            if let p = file.header.gatePresets[preset] { return p }
            if isSpanV2 {
                let mapped = Self.v2PresetAliases[preset] ?? preset
                if let p = file.header.gatePresets[mapped] { return p }
                if let p = Self.defaultV2GatePresets[mapped] { return p }
            } else {
                if let p = Self.defaultV01GatePresets[preset] { return p }
            }
        }
        return file.header.gatePolicy
    }

    private func stripSpecialIds(_ ids: [Int]) -> [Int] {
        let cfg = file.header.config
        return ids.filter { $0 != cfg.padId && $0 != cfg.bosId && $0 != cfg.eosId }
    }

    private func wrapIds(_ contentIds: [Int]) -> [Int] {
        let cfg = file.header.config
        let take = min(contentIds.count, max(1, cfg.maxLen - 2))
        var out: [Int] = []
        out.reserveCapacity(take + 2)
        out.append(cfg.bosId)
        out.append(contentsOf: contentIds.prefix(take))
        out.append(cfg.eosId)
        return out
    }

    private func runSinglePass(
        srcIds: [Int],
        policy: ByakaranGatePolicy,
        maxNewTokens: Int
    ) -> ByakaranIdResult {
        let enc = encode(srcIds)
        let (sentProb, maxTokProb, tokProbs) = detectErrors(enc: enc, srcIds: srcIds)
        if !policy.shouldDecode(sentProb: sentProb, maxTokProb: maxTokProb) {
            return ByakaranIdResult(
                outIds: stripSpecialIds(srcIds),
                sentProb: sentProb,
                maxTokProb: maxTokProb,
                tokErrProbs: tokProbs,
                stepPCopy: [],
                stepTop1Margin: [],
                earlyExit: true,
                passes: 1
            )
        }
        let decoded = decodeGreedy(enc: enc, srcIds: srcIds, maxNewTokens: maxNewTokens)
        return ByakaranIdResult(
            outIds: decoded.outIds,
            sentProb: sentProb,
            maxTokProb: maxTokProb,
            tokErrProbs: tokProbs,
            stepPCopy: decoded.stepPCopy,
            stepTop1Margin: decoded.stepTop1Margin,
            earlyExit: false,
            passes: 1
        )
    }

    public func correctIds(_ srcIds: [Int], opts: ByakaranCorrectionOptions = ByakaranCorrectionOptions()) -> ByakaranIdResult {
        let policy = resolveGatePolicy(opts)
        if srcIds.isEmpty {
            return ByakaranIdResult(
                outIds: [],
                sentProb: 0,
                maxTokProb: 0,
                tokErrProbs: [],
                stepPCopy: [],
                stepTop1Margin: [],
                earlyExit: true,
                passes: 1
            )
        }

        if isSpanV2 {
            return runSpanV2Pass(srcIds: srcIds, policy: policy)
        }

        let maxPasses = min(2, max(1, opts.maxPasses))
        let pass1 = runSinglePass(srcIds: srcIds, policy: policy, maxNewTokens: opts.maxNewTokens)
        if maxPasses >= 2 && !pass1.earlyExit {
            let contentSrc = stripSpecialIds(srcIds)
            if pass1.outIds != contentSrc && !pass1.outIds.isEmpty {
                let pass2Wrapped = wrapIds(pass1.outIds)
                let pass2 = runSinglePass(srcIds: pass2Wrapped, policy: policy, maxNewTokens: opts.maxNewTokens)
                let usePass1 = pass2.earlyExit
                return ByakaranIdResult(
                    outIds: usePass1 ? pass1.outIds : pass2.outIds,
                    sentProb: pass1.sentProb,
                    maxTokProb: pass1.maxTokProb,
                    tokErrProbs: pass1.tokErrProbs,
                    stepPCopy: usePass1 ? pass1.stepPCopy : pass2.stepPCopy,
                    stepTop1Margin: usePass1 ? pass1.stepTop1Margin : pass2.stepTop1Margin,
                    earlyExit: false,
                    passes: 2
                )
            }
        }
        return pass1
    }

    public func correctText(
        tokenizer: ByakaranTokenizer,
        text: String,
        opts: ByakaranCorrectionOptions = ByakaranCorrectionOptions()
    ) -> ByakaranTextResult {
        let cfg = file.header.config
        let maxInput = min(ByakaranTokenizer.defaultMaxInputTokens, max(1, cfg.maxLen - 2))
        let inputText = isSpanV2 ? ByakaranGuard.normalizeNe(text) : text
        let srcIds = tokenizer.encodeWrapped(
            inputText,
            bosId: cfg.bosId,
            eosId: cfg.eosId,
            maxInputTokens: maxInput
        )
        let idRes = correctIds(srcIds, opts: opts)

        let decoded: String
        let dstSpans: [(Int, Int)]
        if idRes.earlyExit {
            decoded = text
            dstSpans = []
        } else {
            let pair = tokenizer.decodeWithSpans(idRes.outIds, skipSpecial: true)
            decoded = isSpanV2 ? ByakaranGuard.normalizeNe(pair.0) : pair.0
            dstSpans = pair.1
        }

        let verified: String
        let diffReport: ByakaranWordDiffReport?
        if opts.verifyWordDiffs {
            if idRes.earlyExit || decoded == inputText {
                diffReport = ByakaranWordDiffReport.unchanged(decoded)
                verified = decoded
            } else {
                let contentSrcIds = stripSpecialIds(srcIds)
                let srcSpans = tokenizer.tokenByteSpansInText(inputText, contentIds: contentSrcIds)
                let signals = ByakaranSpanSignals(
                    srcTokenSpans: srcSpans,
                    tokErrProbs: idRes.tokErrProbs,
                    dstTokenSpans: dstSpans,
                    stepPCopy: idRes.stepPCopy,
                    stepTop1Margin: idRes.stepTop1Margin
                )
                let verifyOpts = ByakaranDiffVerifyOptions(
                    protectedWords: opts.protectedWords,
                    minSpanErrProb: opts.minSpanErrProb,
                    minEditMargin: opts.minEditMargin,
                    maxSpanCopyProb: opts.maxSpanCopyProb
                )
                let report = ByakaranDiffVerify.verifyWordDiffs(
                    srcText: inputText,
                    dstText: decoded,
                    opts: verifyOpts,
                    signals: signals
                )
                verified = report.verifiedText
                diffReport = report
            }
        } else {
            verified = decoded
            diffReport = nil
        }

        let guarded = Self.restoreUnambiguousNepaliGuards(
            src: text,
            candidate: Self.restoreUnambiguousPaani(src: text, candidate: verified)
        )
        let finalText = opts.applyGuard ? ByakaranGuard.byakaranGuard(guarded) : guarded
        return ByakaranTextResult(
            text: finalText,
            sentProb: idRes.sentProb,
            maxTokProb: idRes.maxTokProb,
            earlyExit: idRes.earlyExit,
            passes: idRes.passes,
            diffReport: diffReport
        )
    }

    // MARK: - Zero-FP Nepali structural guards

    private static let paaniCuePrefixes: [String] = [
        "पर्", "परे", "पर्यो", "पिउ", "पिए", "पिय", "खा", "तातो", "चिसो",
        "शुद्ध", "सफा", "ग्लास", "बोतल", "धारा", "खोला", "नदी", "वर्षा",
        "झरी", "कुवा", "इनार", "ट्याङ्की", "उमाल", "बग", "हल्का", "भारी",
    ]

    private static let dativeExperiencerCues: [String] = [
        "मन पर्", "मन लाग", "चाहि", "थाहा", "खानु छ", "जानु छ", "गर्नु छ",
        "भोक लाग", "तिर्खा लाग", "निद्रा लाग", "डर लाग", "दुःख लाग", "रमाइलो लाग",
    ]

    private static let nepaliGuardPunct: Set<Character> = ["।", ",", "?", "!", ";", ":"]

    private static func splitTrailingPunct(_ word: String) -> (String, String) {
        var idx = word.endIndex
        while idx > word.startIndex {
            let prev = word.index(before: idx)
            if nepaliGuardPunct.contains(word[prev]) {
                idx = prev
            } else {
                break
            }
        }
        return (String(word[..<idx]), String(word[idx...]))
    }

    private static func utf8Contains(_ haystack: String, _ needle: String) -> Bool {
        let h = Array(haystack.utf8)
        let n = Array(needle.utf8)
        if n.isEmpty { return true }
        if n.count > h.count { return false }
        for i in 0...(h.count - n.count) {
            var ok = true
            for j in 0..<n.count {
                if h[i + j] != n[j] { ok = false; break }
            }
            if ok { return true }
        }
        return false
    }

    private static func isPaaniWaterOrRainCue(_ tok: String) -> Bool {
        paaniCuePrefixes.contains { tok.utf8.starts(with: $0.utf8) }
    }

    private static func hasDativeExperiencerPredicate(_ text: String) -> Bool {
        dativeExperiencerCues.contains { utf8Contains(text, $0) }
    }

    internal static func restoreUnambiguousPaani(src: String, candidate: String) -> String {
        let hasMisspelled = src.contains("पानि")
        let hasValidPaani = src.contains("पानी")
        if !hasMisspelled && !hasValidPaani {
            return candidate
        }
        let srcWords = src.split(whereSeparator: { $0.isWhitespace }).map(String.init)
        let dstWords = candidate.split(whereSeparator: { $0.isWhitespace }).map(String.init)
        if srcWords.count == dstWords.count {
            var fixed: [String] = []
            fixed.reserveCapacity(dstWords.count)
            var changed = false
            for i in 0..<dstWords.count {
                let (sb, _) = splitTrailingPunct(srcWords[i])
                let (db, dp) = splitTrailingPunct(dstWords[i])
                let restoreMisspelled = (sb == "पानि") && (db == "पनि" || db == "पानि")
                let restoreValid = (sb == "पानी") && (db == "पनि") && (
                    (i > 0 && isPaaniWaterOrRainCue(splitTrailingPunct(srcWords[i - 1]).0)) ||
                    (i + 1 < srcWords.count && isPaaniWaterOrRainCue(splitTrailingPunct(srcWords[i + 1]).0))
                )
                if restoreMisspelled || restoreValid {
                    fixed.append("पानी" + dp)
                    changed = true
                } else {
                    fixed.append(dstWords[i])
                }
            }
            if changed {
                return fixed.joined(separator: " ")
            }
        } else if hasMisspelled
            && srcWords.contains(where: { splitTrailingPunct($0).0 == "पानि" })
            && !candidate.contains("पानी") {
            var fixed: [String] = []
            fixed.reserveCapacity(dstWords.count)
            var changed = false
            for dw in dstWords {
                let (db, dp) = splitTrailingPunct(dw)
                if !changed && (db == "पनि" || db == "पानि") {
                    fixed.append("पानी" + dp)
                    changed = true
                } else {
                    fixed.append(dw)
                }
            }
            if changed {
                return fixed.joined(separator: " ")
            }
        }
        return candidate
    }

    internal static func restoreUnambiguousNepaliGuards(src: String, candidate: String) -> String {
        var out = candidate
        if src.contains("मलाई") && out.contains("मेरो") && hasDativeExperiencerPredicate(src) {
            let sws = src.split(whereSeparator: { $0.isWhitespace }).map(String.init)
            let dws = out.split(whereSeparator: { $0.isWhitespace }).map(String.init)
            if sws.count == dws.count {
                var fixed: [String] = []
                fixed.reserveCapacity(dws.count)
                var changed = false
                for i in 0..<dws.count {
                    let (sb, _) = splitTrailingPunct(sws[i])
                    let (db, dp) = splitTrailingPunct(dws[i])
                    if sb == "मलाई" && db == "मेरो" {
                        fixed.append("मलाई" + dp)
                        changed = true
                    } else {
                        fixed.append(dws[i])
                    }
                }
                if changed {
                    out = fixed.joined(separator: " ")
                }
            }
        }
        if src.contains("मलाइ") {
            let sws = src.split(whereSeparator: { $0.isWhitespace }).map(String.init)
            let dws = out.split(whereSeparator: { $0.isWhitespace }).map(String.init)
            if sws.count == dws.count {
                var fixed: [String] = []
                fixed.reserveCapacity(dws.count)
                var changed = false
                var fixedMalai = false
                for i in 0..<dws.count {
                    let (sb, _) = splitTrailingPunct(sws[i])
                    let (db, dp) = splitTrailingPunct(dws[i])
                    if sb == "मलाइ" && (db == "मलाइ" || db == "मैलेलाइ" || db == "मैलेलाई") {
                        fixed.append("मलाई" + dp)
                        changed = true
                        fixedMalai = true
                    } else if fixedMalai && sb == "छ" && db == "छु" &&
                        (src.contains("खानु छ") || src.contains("जानु छ") || src.contains("गर्नु छ")) {
                        fixed.append("छ" + dp)
                        changed = true
                    } else {
                        fixed.append(dws[i])
                    }
                }
                if changed {
                    out = fixed.joined(separator: " ")
                }
            }
        }
        let swsYo = src.split(whereSeparator: { $0.isWhitespace }).map(String.init)
        let dwsYo = out.split(whereSeparator: { $0.isWhitespace }).map(String.init)
        if swsYo.count == dwsYo.count {
            let pron2p: Set<String> = ["तिमी", "तिमीले", "तिमीहरू", "तिमीहरूले", "तिमीहरु", "तिमीहरुले"]
            let pron1p: Set<String> = ["हामी", "हामीले", "हामीहरू", "हामीहरूले", "हामीहरु", "हामीहरुले"]
            let has2p = swsYo.contains { pron2p.contains(splitTrailingPunct($0).0) }
            let has1p = swsYo.contains { pron1p.contains(splitTrailingPunct($0).0) }
            var fixed: [String] = []
            fixed.reserveCapacity(dwsYo.count)
            var changed = false
            for i in 0..<dwsYo.count {
                let (sb, _) = splitTrailingPunct(swsYo[i])
                let (db, dp) = splitTrailingPunct(dwsYo[i])
                var badYoFlip = false
                let sbUtf8 = Array(sb.utf8)
                let yoUtf8 = Array("यो".utf8)
                if sbUtf8.count >= yoUtf8.count && Array(sbUtf8.suffix(yoUtf8.count)) == yoUtf8 {
                    let stem = String(decoding: sbUtf8.prefix(sbUtf8.count - yoUtf8.count), as: UTF8.self)
                    if (!has2p && db == stem + "यौ")
                        || (!has1p && (db == stem + "यौँ" || db == stem + "यौं")) {
                        badYoFlip = true
                    }
                }
                if badYoFlip {
                    fixed.append(sb + dp)
                    changed = true
                } else {
                    fixed.append(dwsYo[i])
                }
            }
            if changed {
                out = fixed.joined(separator: " ")
            }
        }
        return out
    }

    // MARK: - Span-Only v2 helpers & inference

    public static func clampBoundaryTags(_ predTags: inout [Int], srcIds: [Int], padId: Int) {
        let l = predTags.count
        guard l > 0 else { return }
        if predTags[0] != tagKeep && predTags[0] != tagInsertAfter {
            predTags[0] = tagKeep
        }
        predTags[l - 1] = tagKeep
        for i in 0..<l {
            if i < srcIds.count && srcIds[i] == padId {
                predTags[i] = tagKeep
            }
        }
    }

    public static func extractSpansFromTags(_ predTags: [Int]) -> [ByakaranSpanEdit] {
        let l = predTags.count
        var spans: [ByakaranSpanEdit] = []
        var i = 0
        while i < l {
            let tag = predTags[i]
            if (tag == tagReplaceB || tag == tagReplaceI) && i > 0 && i < l - 1 {
                var j = i + 1
                while j < l - 1 && predTags[j] == tagReplaceI {
                    j += 1
                }
                spans.append(ByakaranSpanEdit(op: tagReplaceB, start: i, end: j))
                i = j
            } else if tag == tagInsertAfter && i < l - 1 {
                spans.append(ByakaranSpanEdit(op: tagInsertAfter, start: i, end: i + 1))
                i += 1
            } else {
                i += 1
            }
        }
        return spans
    }

    public static func applySpanEdits(
        srcIds: [Int],
        predTags: [Int],
        replacements: [Int: [Int]],
        padId: Int
    ) -> [Int] {
        // Key encoding: (op << 24) | start
        let l = srcIds.count
        var out: [Int] = []
        out.reserveCapacity(l)
        var i = 0
        while i < l {
            let tag = predTags[i]
            switch tag {
            case tagKeep:
                if i > 0 && i < l - 1 && srcIds[i] != padId {
                    out.append(srcIds[i])
                }
                i += 1
            case tagDelete:
                i += 1
            case tagInsertAfter:
                if i > 0 && i < l - 1 && srcIds[i] != padId {
                    out.append(srcIds[i])
                }
                if i < l - 1, let rep = replacements[(tagInsertAfter << 24) | i] {
                    out.append(contentsOf: rep)
                }
                i += 1
            case tagReplaceB, tagReplaceI:
                if i > 0 && i < l - 1 {
                    var j = i + 1
                    while j < l - 1 && predTags[j] == tagReplaceI {
                        j += 1
                    }
                    if let rep = replacements[(tagReplaceB << 24) | i], !rep.isEmpty {
                        out.append(contentsOf: rep)
                    } else {
                        for k in i..<j where srcIds[k] != padId {
                            out.append(srcIds[k])
                        }
                    }
                    i = j
                } else {
                    i += 1
                }
            default:
                if i > 0 && i < l - 1 && srcIds[i] != padId {
                    out.append(srcIds[i])
                }
                i += 1
            }
        }
        return out
    }

    private func runSpanV2Pass(srcIds: [Int], policy: ByakaranGatePolicy) -> ByakaranIdResult {
        guard let heads = v2Heads else {
            return ByakaranIdResult(
                outIds: stripSpecialIds(srcIds),
                sentProb: 0,
                maxTokProb: 0,
                tokErrProbs: [],
                stepPCopy: [],
                stepTop1Margin: [],
                earlyExit: true,
                passes: 1
            )
        }
        let cfg = file.header.config
        let l = srcIds.count
        let d = cfg.d

        // Stage A.1: Bidirectional encoder + enc_norm
        let enc = encode(srcIds)

        // Stage A.2: Sentence-level error probability via attention pooling + mean pooling
        var attnW = [Float](repeating: 0, count: l)
        var validCount = 0
        for t in 0..<l {
            if srcIds[t] == cfg.padId {
                attnW[t] = -Float.infinity
            } else {
                var dot: Float = 0
                let hOff = t * d
                for j in 0..<d { dot += enc[hOff + j] * heads.sentPoolQ[j] }
                attnW[t] = dot
                validCount += 1
            }
        }
        if validCount == 0 {
            return ByakaranIdResult(
                outIds: stripSpecialIds(srcIds),
                sentProb: 0,
                maxTokProb: 0,
                tokErrProbs: [],
                stepPCopy: [],
                stepTop1Margin: [],
                earlyExit: true,
                passes: 1
            )
        }
        Self.softmaxInplace(&attnW, l)

        var feat2d = [Float](repeating: 0, count: 2 * d)
        for t in 0..<l {
            if srcIds[t] == cfg.padId { continue }
            let w = attnW[t]
            let hOff = t * d
            for j in 0..<d {
                let hv = enc[hOff + j]
                feat2d[j] += w * hv
                feat2d[d + j] += hv
            }
        }
        let invN = 1.0 / Float(validCount)
        for j in 0..<d { feat2d[d + j] *= invN }

        var sentHidden = [Float](repeating: 0, count: heads.sentErr0.rows)
        heads.sentErr0.forward(feat2d, xOff: 0, out: &sentHidden, outOff: 0)
        for j in 0..<sentHidden.count { sentHidden[j] = Self.silu(sentHidden[j]) }
        var sentLogit = [Float](repeating: 0, count: 1)
        heads.sentErr2.forward(sentHidden, xOff: 0, out: &sentLogit, outOff: 0)
        let sentProb = Self.sigmoid(sentLogit[0])

        // Stage A.3: Early exit if sent_prob < sent_threshold
        if sentProb < policy.sentThreshold {
            return ByakaranIdResult(
                outIds: stripSpecialIds(srcIds),
                sentProb: sentProb,
                maxTokProb: 0,
                tokErrProbs: [],
                stepPCopy: [],
                stepTop1Margin: [],
                earlyExit: true,
                passes: 1
            )
        }

        // Stage A.4: Per-token tagger with margin gate
        let spanMargin = policy.spanMargin ?? Self.defaultSpanMargin
        var predTags = [Int](repeating: Self.tagKeep, count: l)
        var tagHidden = [Float](repeating: 0, count: heads.tagHead0.rows)
        var tagLogits = [Float](repeating: 0, count: Self.numTags)
        var logP = [Float](repeating: 0, count: Self.numTags)
        var tokErrProbs: [Float] = []
        tokErrProbs.reserveCapacity(l)
        var maxTokProb: Float = 0

        for t in 0..<l {
            heads.tagHead0.forward(enc, xOff: t * d, out: &tagHidden, outOff: 0)
            for j in 0..<tagHidden.count { tagHidden[j] = Self.silu(tagHidden[j]) }
            heads.tagHead2.forward(tagHidden, xOff: 0, out: &tagLogits, outOff: 0)
            Self.logSoftmax(tagLogits, out: &logP, len: Self.numTags)

            var bestC = 1
            var bestLogP = logP[1]
            for c in 2..<Self.numTags {
                if logP[c] > bestLogP {
                    bestLogP = logP[c]
                    bestC = c
                }
            }
            let margin = bestLogP - logP[Self.tagKeep]
            predTags[t] = (margin > spanMargin) ? bestC : Self.tagKeep

            let id = srcIds[t]
            if id != cfg.padId && id != cfg.bosId && id != cfg.eosId {
                let pErr = max(0.0, min(1.0, Float(1.0 - exp(Double(logP[Self.tagKeep])))))
                tokErrProbs.append(pErr)
                if pErr > maxTokProb { maxTokProb = pErr }
            }
        }

        // Stage A.5: Boundary clamp
        Self.clampBoundaryTags(&predTags, srcIds: srcIds, padId: cfg.padId)

        // Stage A.6: Extract infill spans
        let spans = Self.extractSpansFromTags(predTags)
        var hasDeletes = false
        if l > 2 {
            for i in 1..<(l - 1) where predTags[i] == Self.tagDelete {
                hasDeletes = true
                break
            }
        }

        if spans.isEmpty && !hasDeletes {
            return ByakaranIdResult(
                outIds: stripSpecialIds(srcIds),
                sentProb: sentProb,
                maxTokProb: maxTokProb,
                tokErrProbs: tokErrProbs,
                stepPCopy: [],
                stepTop1Margin: [],
                earlyExit: true,
                passes: 1
            )
        }

        // Stage B: Local span infill micro-decoder
        let replacements: [Int: [Int]]
        if !spans.isEmpty {
            let maxSpanTokens = min(cfg.maxLen, max(1, policy.maxSpanTokens ?? Self.defaultMaxSpanTokens))
            replacements = decodeSpansV2(srcIds: srcIds, enc: enc, spans: spans, heads: heads, maxSpanTokens: maxSpanTokens)
        } else {
            replacements = [:]
        }

        let outIds = Self.applySpanEdits(srcIds: srcIds, predTags: predTags, replacements: replacements, padId: cfg.padId)
        return ByakaranIdResult(
            outIds: outIds,
            sentProb: sentProb,
            maxTokProb: maxTokProb,
            tokErrProbs: tokErrProbs,
            stepPCopy: [],
            stepTop1Margin: [],
            earlyExit: false,
            passes: 1
        )
    }

    private func decodeSpansV2(
        srcIds: [Int],
        enc: [Float],
        spans: [ByakaranSpanEdit],
        heads: V2Heads,
        maxSpanTokens: Int
    ) -> [Int: [Int]] {
        let cfg = file.header.config
        let l = srcIds.count
        let d = cfg.d
        let vSize = cfg.vocabSize
        let nHeads = cfg.nHeads
        let nKv = cfg.nKvHeads
        let headDim = cfg.headDim
        let kvDim = cfg.kvDim
        let decFf = cfg.dDecFf
        let headsPerKv = nHeads / nKv
        let invScale = 1.0 / sqrt(Float(headDim))

        // Precompute cross-attention K/V once per decoder layer
        var crossK = Array(repeating: [Float](repeating: 0, count: l * kvDim), count: cfg.nDec)
        var crossV = Array(repeating: [Float](repeating: 0, count: l * kvDim), count: cfg.nDec)
        for li in 0..<cfg.nDec {
            let layer = decLayers[li]
            for t in 0..<l {
                linearQ(layer.crossK, enc, t * d, &crossK[li], t * kvDim)
                linearQ(layer.crossV, enc, t * d, &crossV[li], t * kvDim)
            }
        }

        var selfK = Array(repeating: [Float](repeating: 0, count: maxSpanTokens * kvDim), count: cfg.nDec)
        var selfV = Array(repeating: [Float](repeating: 0, count: maxSpanTokens * kvDim), count: cfg.nDec)

        var spanFeat = [Float](repeating: 0, count: 5 * d)
        var spanProjOut = [Float](repeating: 0, count: d)
        var cond = [Float](repeating: 0, count: d)
        var x = [Float](repeating: 0, count: d)
        var norm = [Float](repeating: 0, count: d)
        var q = [Float](repeating: 0, count: d)
        var attnOut = [Float](repeating: 0, count: d)
        var projOut = [Float](repeating: 0, count: d)
        var selfScores = [Float](repeating: 0, count: maxSpanTokens)
        var crossScores = [Float](repeating: 0, count: l)
        var ffn12 = [Float](repeating: 0, count: 2 * decFf)
        var ffnAct = [Float](repeating: 0, count: decFf)
        var logits = [Float](repeating: 0, count: vSize)

        var replacements: [Int: [Int]] = [:]
        replacements.reserveCapacity(spans.count)

        for span in spans {
            let sIdx = max(0, min(l - 1, span.start))
            let eLast = max(0, min(l - 1, span.end - 1))
            let lIdxPos = max(0, min(l - 1, span.start - 1))
            let rIdx = max(0, min(l - 1, span.end))

            for j in 0..<d {
                spanFeat[j] = enc[sIdx * d + j]
                spanFeat[d + j] = enc[eLast * d + j]
                spanFeat[2 * d + j] = 0
                spanFeat[3 * d + j] = enc[lIdxPos * d + j]
                spanFeat[4 * d + j] = enc[rIdx * d + j]
            }
            let spanEndClamped = min(l, span.end)
            let spanStartClamped = max(0, min(spanEndClamped, span.start))
            if spanStartClamped < spanEndClamped {
                for t in spanStartClamped..<spanEndClamped {
                    let hOff = t * d
                    for j in 0..<d { spanFeat[2 * d + j] += enc[hOff + j] }
                }
                let invC = 1.0 / Float(spanEndClamped - spanStartClamped)
                for j in 0..<d { spanFeat[2 * d + j] *= invC }
            } else {
                for j in 0..<d { spanFeat[2 * d + j] = enc[sIdx * d + j] }
            }

            linearQ(heads.spanProj, spanFeat, 0, &spanProjOut, 0)
            let opOff = max(0, min(Self.numTags - 1, span.op)) * d
            for j in 0..<d {
                spanProjOut[j] += (heads.spanProjBias?[j] ?? 0) + heads.spanOpEmb[opOff + j]
            }
            Self.rmsnorm(spanProjOut, 0, heads.spanNorm, &cond, 0, d)

            var generated: [Int] = []
            generated.reserveCapacity(maxSpanTokens)
            var prevTok = cfg.bosId

            for step in 0..<maxSpanTokens {
                if step == 0 {
                    for j in 0..<d { x[j] = cond[j] }
                } else {
                    lookupEmb(prevTok, &x, 0)
                }

                for li in 0..<cfg.nDec {
                    let layer = decLayers[li]
                    // (a) Causal self-attention with RoPE at pos = step
                    Self.rmsnorm(x, 0, layer.n1, &norm, 0, d)
                    linearQ(layer.selfQ, norm, 0, &q, 0)
                    linearQ(layer.selfK, norm, 0, &selfK[li], step * kvDim)
                    linearQ(layer.selfV, norm, 0, &selfV[li], step * kvDim)
                    for hi in 0..<nHeads { applyRope(&q, hi * headDim, step) }
                    for kvi in 0..<nKv { applyRope(&selfK[li], step * kvDim + kvi * headDim, step) }

                    for i in 0..<d { attnOut[i] = 0 }
                    let seqLen = step + 1
                    for hi in 0..<nHeads {
                        let kvi = hi / headsPerKv
                        let qOff = hi * headDim
                        for u in 0..<seqLen {
                            let kOff = u * kvDim + kvi * headDim
                            var dot: Float = 0
                            for j in 0..<headDim { dot += q[qOff + j] * selfK[li][kOff + j] }
                            selfScores[u] = dot * invScale
                        }
                        Self.softmaxInplace(&selfScores, seqLen)
                        for u in 0..<seqLen {
                            let p = selfScores[u]
                            let vOff = u * kvDim + kvi * headDim
                            for j in 0..<headDim { attnOut[qOff + j] += p * selfV[li][vOff + j] }
                        }
                    }
                    linearQ(layer.selfO, attnOut, 0, &projOut, 0)
                    for j in 0..<d { x[j] += projOut[j] }

                    // (b) Cross-attention (no RoPE, cached K/V)
                    Self.rmsnorm(x, 0, layer.n2, &norm, 0, d)
                    linearQ(layer.crossQ, norm, 0, &q, 0)
                    for i in 0..<d { attnOut[i] = 0 }
                    for hi in 0..<nHeads {
                        let kvi = hi / headsPerKv
                        let qOff = hi * headDim
                        for u in 0..<l {
                            if srcIds[u] == cfg.padId {
                                crossScores[u] = -Float.infinity
                            } else {
                                let kOff = u * kvDim + kvi * headDim
                                var dot: Float = 0
                                for j in 0..<headDim { dot += q[qOff + j] * crossK[li][kOff + j] }
                                crossScores[u] = dot * invScale
                            }
                        }
                        Self.softmaxInplace(&crossScores, l)
                        for u in 0..<l {
                            let p = crossScores[u]
                            let vOff = u * kvDim + kvi * headDim
                            for j in 0..<headDim { attnOut[qOff + j] += p * crossV[li][vOff + j] }
                        }
                    }
                    linearQ(layer.crossO, attnOut, 0, &projOut, 0)
                    for j in 0..<d { x[j] += projOut[j] }

                    // (c) SwiGLU FFN
                    Self.rmsnorm(x, 0, layer.n3, &norm, 0, d)
                    linearQ(layer.w12, norm, 0, &ffn12, 0)
                    for j in 0..<decFf { ffnAct[j] = Self.silu(ffn12[j]) * ffn12[decFf + j] }
                    linearQ(layer.w3, ffnAct, 0, &projOut, 0)
                    for j in 0..<d { x[j] += projOut[j] }
                }

                Self.rmsnorm(x, 0, decNorm, &norm, 0, d)
                linearQ(tokEmb, norm, 0, &logits, 0)

                if cfg.padId >= 0 && cfg.padId < vSize { logits[cfg.padId] = -1e4 }
                if cfg.bosId >= 0 && cfg.bosId < vSize { logits[cfg.bosId] = -1e4 }
                if step == 0 && cfg.eosId >= 0 && cfg.eosId < vSize { logits[cfg.eosId] = -1e4 }

                var bestId = 0
                var bestLogit = -Float.infinity
                for idx in 0..<vSize {
                    let val = logits[idx]
                    if val > bestLogit {
                        bestLogit = val
                        bestId = idx
                    }
                }
                if bestId == cfg.eosId { break }
                generated.append(bestId)
                prevTok = bestId
            }

            replacements[(span.op << 24) | span.start] = generated
        }

        return replacements
    }

    // MARK: - Math helpers

    private static func rmsnorm(_ x: [Float], _ xOff: Int, _ w: [Float], _ out: inout [Float], _ outOff: Int, _ len: Int) {
        var ss: Float = 0
        for i in 0..<len {
            let v = x[xOff + i]
            ss += v * v
        }
        let inv = 1.0 / sqrt(ss / Float(len) + 1e-6)
        for i in 0..<len {
            out[outOff + i] = x[xOff + i] * inv * w[i]
        }
    }

    private func applyRope(_ vec: inout [Float], _ off: Int, _ pos: Int) {
        let half = invFreq.count
        for i in 0..<half {
            let ang = Float(pos) * invFreq[i]
            let c = cos(ang)
            let s = sin(ang)
            let x0 = vec[off + 2 * i]
            let x1 = vec[off + 2 * i + 1]
            vec[off + 2 * i] = x0 * c - x1 * s
            vec[off + 2 * i + 1] = x0 * s + x1 * c
        }
    }

    private static func sigmoid(_ x: Float) -> Float {
        1.0 / (1.0 + exp(-x))
    }

    private static func silu(_ x: Float) -> Float {
        x / (1.0 + exp(-x))
    }

    private static func softmaxInplace(_ x: inout [Float], _ len: Int) {
        guard len > 0 else { return }
        var m = x[0]
        for i in 1..<len { if x[i] > m { m = x[i] } }
        guard m.isFinite else {
            let u = 1.0 / Float(len)
            for i in 0..<len { x[i] = u }
            return
        }
        var sum: Float = 0
        for i in 0..<len {
            let e = exp(x[i] - m)
            x[i] = e
            sum += e
        }
        let inv = sum > 0 ? 1.0 / sum : 0
        for i in 0..<len { x[i] *= inv }
    }

    private static func logSoftmax(_ logits: [Float], out: inout [Float], len: Int) {
        guard len > 0 else { return }
        var m = logits[0]
        for i in 1..<len { if logits[i] > m { m = logits[i] } }
        guard m.isFinite else {
            let u = -Float(log(Double(len)))
            for i in 0..<len { out[i] = u }
            return
        }
        var sumExp: Double = 0
        for i in 0..<len {
            sumExp += exp(Double(logits[i] - m))
        }
        let logZ = Double(m) + log(sumExp)
        for i in 0..<len {
            out[i] = Float(Double(logits[i]) - logZ)
        }
    }

    private func linearQ(_ w: QuantWeight, _ x: [Float], _ xOff: Int, _ out: inout [Float], _ outOff: Int) {
        Byk4Quant.matvec(
            data: file.data,
            wBaseOffset: w.baseOffset,
            dtype: w.dtype,
            rows: w.rows,
            cols: w.cols,
            x: x,
            xOff: xOff,
            out: &out,
            outOff: outOff
        )
    }

    private func lookupEmb(_ tokenId: Int, _ out: inout [Float], _ outOff: Int) {
        let idx = max(0, min(tokEmb.rows - 1, tokenId))
        Byk4Quant.embedRow(data: file.data, wBaseOffset: tokEmb.baseOffset, dtype: tokEmb.dtype, rowIdx: idx, cols: tokEmb.cols, out: &out, outOff: outOff)
    }

    // MARK: - Encoder

    private func encode(_ srcIds: [Int]) -> [Float] {
        let cfg = file.header.config
        let s = srcIds.count
        let d = cfg.d
        let nHeads = cfg.nHeads
        let nKv = cfg.nKvHeads
        let headDim = cfg.headDim
        let kvDim = cfg.kvDim
        let ff = cfg.ff
        let headsPerKv = nHeads / nKv
        let invScale = 1.0 / sqrt(Float(headDim))

        var h = [Float](repeating: 0, count: s * d)
        for t in 0..<s {
            lookupEmb(srcIds[t], &h, t * d)
        }

        var norm = [Float](repeating: 0, count: d)
        var q = [Float](repeating: 0, count: s * d)
        var k = [Float](repeating: 0, count: s * kvDim)
        var v = [Float](repeating: 0, count: s * kvDim)
        var attnOut = [Float](repeating: 0, count: d)
        var projOut = [Float](repeating: 0, count: d)
        var scores = [Float](repeating: 0, count: s)
        var ffn12 = [Float](repeating: 0, count: 2 * ff)
        var ffnAct = [Float](repeating: 0, count: ff)

        for layer in encLayers {
            for t in 0..<s {
                Self.rmsnorm(h, t * d, layer.n1, &norm, 0, d)
                linearQ(layer.qProj, norm, 0, &q, t * d)
                linearQ(layer.kProj, norm, 0, &k, t * kvDim)
                linearQ(layer.vProj, norm, 0, &v, t * kvDim)
                for hi in 0..<nHeads { applyRope(&q, t * d + hi * headDim, t) }
                for kvi in 0..<nKv { applyRope(&k, t * kvDim + kvi * headDim, t) }
            }

            for t in 0..<s {
                for i in 0..<d { attnOut[i] = 0 }
                for hi in 0..<nHeads {
                    let kvi = hi / headsPerKv
                    let qOff = t * d + hi * headDim
                    for u in 0..<s {
                        if srcIds[u] == cfg.padId {
                            scores[u] = -Float.infinity
                        } else {
                            let kOff = u * kvDim + kvi * headDim
                            var dot: Float = 0
                            for j in 0..<headDim { dot += q[qOff + j] * k[kOff + j] }
                            scores[u] = dot * invScale
                        }
                    }
                    Self.softmaxInplace(&scores, s)
                    let outHeadOff = hi * headDim
                    for u in 0..<s {
                        let p = scores[u]
                        let vOff = u * kvDim + kvi * headDim
                        for j in 0..<headDim { attnOut[outHeadOff + j] += p * v[vOff + j] }
                    }
                }
                linearQ(layer.oProj, attnOut, 0, &projOut, 0)
                for j in 0..<d { h[t * d + j] += projOut[j] }
            }

            for t in 0..<s {
                Self.rmsnorm(h, t * d, layer.n2, &norm, 0, d)
                linearQ(layer.w12, norm, 0, &ffn12, 0)
                for j in 0..<ff { ffnAct[j] = Self.silu(ffn12[j]) * ffn12[ff + j] }
                linearQ(layer.w3, ffnAct, 0, &projOut, 0)
                for j in 0..<d { h[t * d + j] += projOut[j] }
            }
        }

        for t in 0..<s {
            Self.rmsnorm(h, t * d, encNorm, &norm, 0, d)
            for j in 0..<d { h[t * d + j] = norm[j] }
        }
        return h
    }

    // MARK: - Dual-head error detector

    private func detectErrors(enc: [Float], srcIds: [Int]) -> (Float, Float, [Float]) {
        guard let heads = v1Heads else { return (0, 0, []) }
        let cfg = file.header.config
        let s = srcIds.count
        let d = cfg.d

        var tokLogits = [Float](repeating: 0, count: s)
        var validIndices: [Int] = []
        validIndices.reserveCapacity(s)
        var tokProbs: [Float] = []
        tokProbs.reserveCapacity(s)
        var maxTok: Float = 0
        var single = [Float](repeating: 0, count: 1)

        for t in 0..<s {
            let id = srcIds[t]
            heads.tokErrHead.forward(enc, xOff: t * d, out: &single, outOff: 0)
            let logit = single[0]
            tokLogits[t] = logit
            if id != cfg.padId {
                validIndices.append(t)
            }
            if id != cfg.padId && id != cfg.bosId && id != cfg.eosId {
                let p = Self.sigmoid(logit)
                tokProbs.append(p)
                if p > maxTok { maxTok = p }
            }
        }

        let validCount = validIndices.count
        if validCount == 0 {
            return (0, 0, tokProbs)
        }

        var meanPool = [Float](repeating: 0, count: d)
        var maxPool = [Float](repeating: -Float.infinity, count: d)
        var validLogits = [Float](repeating: 0, count: validCount)

        for vi in 0..<validCount {
            let t = validIndices[vi]
            let hOff = t * d
            for j in 0..<d {
                let hv = enc[hOff + j]
                meanPool[j] += hv
                if hv > maxPool[j] { maxPool[j] = hv }
            }
            validLogits[vi] = tokLogits[t]
        }
        let invN = 1.0 / Float(validCount)
        for j in 0..<d { meanPool[j] *= invN }

        Self.softmaxInplace(&validLogits, validCount)
        var errPool = [Float](repeating: 0, count: d)
        for vi in 0..<validCount {
            let t = validIndices[vi]
            let w = validLogits[vi]
            let hOff = t * d
            for j in 0..<d { errPool[j] += w * enc[hOff + j] }
        }

        var feat = [Float](repeating: 0, count: 3 * d)
        for j in 0..<d {
            feat[j] = meanPool[j]
            feat[d + j] = maxPool[j]
            feat[2 * d + j] = errPool[j]
        }

        var hidden = [Float](repeating: 0, count: heads.sentErr0.rows)
        heads.sentErr0.forward(feat, xOff: 0, out: &hidden, outOff: 0)
        for j in 0..<hidden.count { hidden[j] = Self.silu(hidden[j]) }
        var sentLogit = [Float](repeating: 0, count: 1)
        heads.sentErr2.forward(hidden, xOff: 0, out: &sentLogit, outOff: 0)
        return (Self.sigmoid(sentLogit[0]), maxTok, tokProbs)
    }

    // MARK: - KV-cached greedy decoder + Pointer-Generator copy gate

    private struct DecodeOut {
        let outIds: [Int]
        let stepPCopy: [Float]
        let stepTop1Margin: [Float]
    }

    private func decodeGreedy(enc: [Float], srcIds: [Int], maxNewTokens: Int) -> DecodeOut {
        guard let heads = v1Heads else {
            return DecodeOut(outIds: stripSpecialIds(srcIds), stepPCopy: [], stepTop1Margin: [])
        }
        let cfg = file.header.config
        let s = srcIds.count
        let d = cfg.d
        let vSize = cfg.vocabSize
        let nHeads = cfg.nHeads
        let nKv = cfg.nKvHeads
        let headDim = cfg.headDim
        let kvDim = cfg.kvDim
        let ff = cfg.dDecFf
        let headsPerKv = nHeads / nKv
        let invScale = 1.0 / sqrt(Float(headDim))
        let invCopyScale = 1.0 / sqrt(Float(d))
        let maxSteps = min(maxNewTokens, max(1, cfg.maxLen - 1))

        // Precompute cross-attention K/V per decoder layer
        var crossK = Array(repeating: [Float](repeating: 0, count: s * kvDim), count: cfg.nDec)
        var crossV = Array(repeating: [Float](repeating: 0, count: s * kvDim), count: cfg.nDec)
        for li in 0..<cfg.nDec {
            let layer = decLayers[li]
            for t in 0..<s {
                linearQ(layer.crossK, enc, t * d, &crossK[li], t * kvDim)
                linearQ(layer.crossV, enc, t * d, &crossV[li], t * kvDim)
            }
        }

        // Precompute copy keys
        var copyKeys = [Float](repeating: 0, count: s * d)
        for t in 0..<s {
            heads.copyK.forward(enc, xOff: t * d, out: &copyKeys, outOff: t * d)
        }

        // Self-attention KV cache
        var selfK = Array(repeating: [Float](repeating: 0, count: maxSteps * kvDim), count: cfg.nDec)
        var selfV = Array(repeating: [Float](repeating: 0, count: maxSteps * kvDim), count: cfg.nDec)

        var x = [Float](repeating: 0, count: d)
        var norm = [Float](repeating: 0, count: d)
        var q = [Float](repeating: 0, count: d)
        var attnOut = [Float](repeating: 0, count: d)
        var projOut = [Float](repeating: 0, count: d)
        var selfScores = [Float](repeating: 0, count: maxSteps)
        var crossScores = [Float](repeating: 0, count: s)
        var ffn12 = [Float](repeating: 0, count: 2 * ff)
        var ffnAct = [Float](repeating: 0, count: ff)
        var logits = [Float](repeating: 0, count: vSize)
        var copyQuery = [Float](repeating: 0, count: d)
        var copyScores = [Float](repeating: 0, count: s)
        var copyCtx = [Float](repeating: 0, count: d)
        var gateIn = [Float](repeating: 0, count: 2 * d)
        var gateOut = [Float](repeating: 0, count: 1)

        var outIds: [Int] = []
        var stepPCopy: [Float] = []
        var stepMargin: [Float] = []
        var curTok = cfg.bosId

        for step in 0..<maxSteps {
            lookupEmb(curTok, &x, 0)

            for li in 0..<cfg.nDec {
                let layer = decLayers[li]
                Self.rmsnorm(x, 0, layer.n1, &norm, 0, d)
                linearQ(layer.selfQ, norm, 0, &q, 0)
                linearQ(layer.selfK, norm, 0, &selfK[li], step * kvDim)
                linearQ(layer.selfV, norm, 0, &selfV[li], step * kvDim)
                for hi in 0..<nHeads { applyRope(&q, hi * headDim, step) }
                for kvi in 0..<nKv { applyRope(&selfK[li], step * kvDim + kvi * headDim, step) }

                for i in 0..<d { attnOut[i] = 0 }
                let seqLen = step + 1
                for hi in 0..<nHeads {
                    let kvi = hi / headsPerKv
                    let qOff = hi * headDim
                    for u in 0..<seqLen {
                        let kOff = u * kvDim + kvi * headDim
                        var dot: Float = 0
                        for j in 0..<headDim { dot += q[qOff + j] * selfK[li][kOff + j] }
                        selfScores[u] = dot * invScale
                    }
                    Self.softmaxInplace(&selfScores, seqLen)
                    for u in 0..<seqLen {
                        let p = selfScores[u]
                        let vOff = u * kvDim + kvi * headDim
                        for j in 0..<headDim { attnOut[qOff + j] += p * selfV[li][vOff + j] }
                    }
                }
                linearQ(layer.selfO, attnOut, 0, &projOut, 0)
                for j in 0..<d { x[j] += projOut[j] }

                // Cross-attention
                Self.rmsnorm(x, 0, layer.n2, &norm, 0, d)
                linearQ(layer.crossQ, norm, 0, &q, 0)
                for i in 0..<d { attnOut[i] = 0 }
                for hi in 0..<nHeads {
                    let kvi = hi / headsPerKv
                    let qOff = hi * headDim
                    for u in 0..<s {
                        let kOff = u * kvDim + kvi * headDim
                        var dot: Float = 0
                        for j in 0..<headDim { dot += q[qOff + j] * crossK[li][kOff + j] }
                        crossScores[u] = dot * invScale
                    }
                    Self.softmaxInplace(&crossScores, s)
                    for u in 0..<s {
                        let p = crossScores[u]
                        let vOff = u * kvDim + kvi * headDim
                        for j in 0..<headDim { attnOut[qOff + j] += p * crossV[li][vOff + j] }
                    }
                }
                linearQ(layer.crossO, attnOut, 0, &projOut, 0)
                for j in 0..<d { x[j] += projOut[j] }

                // FFN
                Self.rmsnorm(x, 0, layer.n3, &norm, 0, d)
                linearQ(layer.w12, norm, 0, &ffn12, 0)
                for j in 0..<ff { ffnAct[j] = Self.silu(ffn12[j]) * ffn12[ff + j] }
                linearQ(layer.w3, ffnAct, 0, &projOut, 0)
                for j in 0..<d { x[j] += projOut[j] }
            }

            Self.rmsnorm(x, 0, decNorm, &norm, 0, d)

            // Tied LM head
            linearQ(tokEmb, norm, 0, &logits, 0)
            Self.softmaxInplace(&logits, vSize)

            // Pointer-Generator copy gate in f32
            heads.copyQ.forward(norm, xOff: 0, out: &copyQuery, outOff: 0)
            for t in 0..<s {
                var dot: Float = 0
                let kOff = t * d
                for j in 0..<d { dot += copyQuery[j] * copyKeys[kOff + j] }
                copyScores[t] = dot * invCopyScale
            }
            Self.softmaxInplace(&copyScores, s)

            for j in 0..<d { copyCtx[j] = 0 }
            for t in 0..<s {
                let p = copyScores[t]
                for j in 0..<d { copyCtx[j] += p * enc[t * d + j] }
            }
            for j in 0..<d {
                gateIn[j] = norm[j]
                gateIn[d + j] = copyCtx[j]
            }
            heads.copyGate.forward(gateIn, xOff: 0, out: &gateOut, outOff: 0)
            let pCopy = Self.sigmoid(gateOut[0])
            let pGen = 1.0 - pCopy

            for i in 0..<vSize { logits[i] *= pGen }
            for t in 0..<s {
                let sid = srcIds[t]
                if sid >= 0 && sid < vSize {
                    logits[sid] += pCopy * copyScores[t]
                }
            }

            var bestId = 0
            var bestProb: Float = -1
            var secondProb: Float = -1
            for i in 0..<vSize {
                let p = logits[i]
                if p > bestProb {
                    secondProb = bestProb
                    bestProb = p
                    bestId = i
                } else if p > secondProb {
                    secondProb = p
                }
            }

            if bestId == cfg.eosId { break }
            outIds.append(bestId)
            stepPCopy.append(pCopy)
            stepMargin.append(max(0, bestProb - max(0, secondProb)))
            curTok = bestId
        }

        return DecodeOut(outIds: outIds, stepPCopy: stepPCopy, stepTop1Margin: stepMargin)
    }
}

/// Builder for creating valid `.byk4` (v1 or v2) binary buffers in Swift unit tests.
public final class Byk4Builder {
    private let modelVersion: String
    private let embQuant: Byk4DType?
    private let config: ByakaranConfig
    private let gatePolicy: ByakaranGatePolicy
    private let gatePresets: [String: ByakaranGatePolicy]
    private let formatVersion: UInt32
    private let arch: String?
    private let omitBlockSize: Bool
    private let useV2ConfigKeys: Bool
    private var tensors: [[String: Any]] = []
    private var payload = Data()

    public init(
        modelVersion: String = "v0.1",
        embQuant: Byk4DType? = .q8_0,
        config: ByakaranConfig,
        gatePolicy: ByakaranGatePolicy = ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.35),
        gatePresets: [String: ByakaranGatePolicy] = ByakaranModel.defaultV01GatePresets,
        formatVersion: UInt32 = Byk4File.formatVersionV1,
        arch: String? = nil,
        omitBlockSize: Bool = false,
        useV2ConfigKeys: Bool? = nil
    ) {
        self.modelVersion = modelVersion
        self.embQuant = embQuant
        self.config = config
        self.gatePolicy = gatePolicy
        self.gatePresets = gatePresets
        self.formatVersion = formatVersion
        self.arch = arch
        self.omitBlockSize = omitBlockSize
        self.useV2ConfigKeys = useV2ConfigKeys ?? (formatVersion == Byk4File.formatVersionV2)
    }

    public func addTensor(name: String, shape: [Int], dtype: Byk4DType, data: Data) {
        let aligned = Byk4File.alignUp(payload.count, Byk4File.alignment)
        if aligned > payload.count {
            payload.append(Data(count: aligned - payload.count))
        }
        let offset = payload.count
        payload.append(data)
        var entry: [String: Any] = [
            "name": name,
            "shape": shape,
            "dtype": dtype.rawValue,
            "offset": offset,
            "nbytes": data.count,
        ]
        if !omitBlockSize {
            entry["block_size"] = dtype.blockSize
        }
        tensors.append(entry)
    }

    public func finish() throws -> Data {
        func policyDict(_ p: ByakaranGatePolicy, omitMode: Bool) -> [String: Any] {
            var d: [String: Any] = ["sent_threshold": p.sentThreshold]
            if !omitMode { d["mode"] = p.mode.rawValue }
            if let m = p.maxTokThreshold { d["max_tok_threshold"] = m }
            if let w = p.weight { d["weight"] = w }
            if let sm = p.spanMargin { d["span_margin"] = sm }
            if let ms = p.maxSpanTokens { d["max_span_tokens"] = ms }
            if let ps = p.passes { d["passes"] = ps }
            return d
        }
        let cfgObj: [String: Any]
        if useV2ConfigKeys {
            var c: [String: Any] = [
                "vocab_size": config.vocabSize,
                "d_model": config.d,
                "n_enc": config.nEnc,
                "n_dec": config.nDec,
                "n_heads": config.nHeads,
                "n_kv_heads": config.nKvHeads,
                "d_ff": config.ff,
                "max_len": config.maxLen,
                "pad_id": config.padId,
                "bos_id": config.bosId,
                "eos_id": config.eosId,
            ]
            if config.dDecFf != config.ff {
                c["d_dec_ff"] = config.dDecFf
            }
            cfgObj = c
        } else {
            cfgObj = (try JSONSerialization.jsonObject(with: JSONEncoder().encode(config)) as? [String: Any]) ?? [:]
        }
        var presetsDict: [String: Any] = [:]
        let isV2 = formatVersion == Byk4File.formatVersionV2
        for (k, v) in gatePresets {
            presetsDict[k] = policyDict(v, omitMode: isV2)
        }

        var headerDict: [String: Any] = [
            "format": isV2 ? Byk4File.formatNameV2 : "byk4",
            "model_version": modelVersion,
            "weight_tying": ["lm_head.weight": "tok_emb.weight"],
            "config": cfgObj,
            "gate_policy": policyDict(gatePolicy, omitMode: false),
            "gate_presets": presetsDict,
            "tensors": tensors,
        ]
        if isV2 {
            headerDict["format_version"] = Int(formatVersion)
        }
        if let arch = arch {
            headerDict["arch"] = arch
        }
        if let embQuant = embQuant {
            headerDict["emb_quant"] = embQuant.rawValue
        }
        let headerJson = try JSONSerialization.data(withJSONObject: headerDict)
        let payloadBase = Byk4File.alignUp(12 + headerJson.count, Byk4File.alignment)

        var out = Data(capacity: payloadBase + payload.count)
        out.append(contentsOf: Byk4File.magic)
        var ver = formatVersion.littleEndian
        withUnsafeBytes(of: &ver) { out.append(contentsOf: $0) }
        var hLen = UInt32(headerJson.count).littleEndian
        withUnsafeBytes(of: &hLen) { out.append(contentsOf: $0) }
        out.append(headerJson)
        if payloadBase > out.count {
            out.append(Data(count: payloadBase - out.count))
        }
        out.append(payload)
        return out
    }
}
