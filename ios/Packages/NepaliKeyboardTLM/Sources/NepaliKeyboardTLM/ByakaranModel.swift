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
}

public struct ByakaranGatePolicy: Equatable, Sendable {
    public let mode: ByakaranGateMode
    public let sentThreshold: Float
    public let maxTokThreshold: Float?
    public let weight: Float?

    public init(
        mode: ByakaranGateMode,
        sentThreshold: Float,
        maxTokThreshold: Float? = nil,
        weight: Float? = nil
    ) {
        self.mode = mode
        self.sentThreshold = sentThreshold
        self.maxTokThreshold = maxTokThreshold
        self.weight = weight
    }

    public func shouldDecode(sentProb: Float, maxTokProb: Float) -> Bool {
        switch mode {
        case .sentOnly:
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
    public let maxLen: Int
    public let padId: Int
    public let bosId: Int
    public let eosId: Int

    public var headDim: Int { d / nHeads }
    public var kvDim: Int { nKvHeads * headDim }

    enum CodingKeys: String, CodingKey {
        case vocabSize = "vocab_size"
        case d
        case nEnc = "n_enc"
        case nDec = "n_dec"
        case nHeads = "n_heads"
        case nKvHeads = "n_kv_heads"
        case ff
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
        eosId: Int
    ) {
        self.vocabSize = vocabSize
        self.d = d
        self.nEnc = nEnc
        self.nDec = nDec
        self.nHeads = nHeads
        self.nKvHeads = nKvHeads
        self.ff = ff
        self.maxLen = maxLen
        self.padId = padId
        self.bosId = bosId
        self.eosId = eosId
    }

    public func validate() throws {
        guard vocabSize > 0, d > 0, nHeads > 0, nKvHeads > 0 else {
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
        guard version == formatVersion else {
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

        let gatePolicy = try parseGatePolicy(root["gate_policy"])
        var gatePresets: [String: ByakaranGatePolicy] = [:]
        if let presetsObj = root["gate_presets"] as? [String: Any] {
            for (k, v) in presetsObj {
                gatePresets[k] = try parseGatePolicy(v)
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
                  let blockSize = (item["block_size"] as? NSNumber)?.intValue,
                  let offset = (item["offset"] as? NSNumber)?.intValue,
                  let nbytes = (item["nbytes"] as? NSNumber)?.intValue else {
                throw Byk4Error.invalidFormat("Malformed tensor entry")
            }
            guard payloadBase + offset + nbytes <= data.count else {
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
            modelVersion: modelVersion,
            embQuant: embQuant,
            config: config,
            gatePolicy: gatePolicy,
            gatePresets: gatePresets,
            tensors: tensors
        )
        return Byk4File(header: header, payloadBaseOffset: payloadBase, data: data, tensorMap: tensorMap)
    }

    private static func parseGatePolicy(_ raw: Any?) throws -> ByakaranGatePolicy {
        guard let obj = raw as? [String: Any],
              let modeStr = obj["mode"] as? String,
              let mode = ByakaranGateMode(rawValue: modeStr),
              let sentTh = (obj["sent_threshold"] as? NSNumber)?.floatValue else {
            throw Byk4Error.invalidFormat("Invalid gate_policy")
        }
        return ByakaranGatePolicy(
            mode: mode,
            sentThreshold: sentTh,
            maxTokThreshold: (obj["max_tok_threshold"] as? NSNumber)?.floatValue,
            weight: (obj["weight"] as? NSNumber)?.floatValue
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

/// Pure-Swift Byakaran v0.1 Transformer encoder-decoder with Dual-Head Error Detector,
/// KV-cached greedy decoder, Pointer-Generator copy gate, and optional 2-pass refinement.
public final class ByakaranModel: @unchecked Sendable {
    public static let defaultV01GatePresets: [String: ByakaranGatePolicy] = [
        "balanced": ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.35),
        "high_prec_90": ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.8),
        "strict_95": ByakaranGatePolicy(mode: .weighted, sentThreshold: 0.96, maxTokThreshold: 0.96, weight: 0.5),
        "ultra_safe_97": ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.98),
        "max_safe_98": ByakaranGatePolicy(mode: .weighted, sentThreshold: 0.99, maxTokThreshold: 0.99, weight: 0.5),
    ]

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
    private let tokErrHead: Fp16Linear
    private let sentErr0: Fp16Linear
    private let sentErr2: Fp16Linear
    private let decLayers: [DecLayer]
    private let decNorm: [Float]
    private let copyQ: Fp16Linear
    private let copyK: Fp16Linear
    private let copyGate: Fp16Linear
    private let invFreq: [Float]

    private init(
        file: Byk4File,
        tokEmb: QuantWeight,
        encLayers: [EncLayer],
        encNorm: [Float],
        tokErrHead: Fp16Linear,
        sentErr0: Fp16Linear,
        sentErr2: Fp16Linear,
        decLayers: [DecLayer],
        decNorm: [Float],
        copyQ: Fp16Linear,
        copyK: Fp16Linear,
        copyGate: Fp16Linear,
        invFreq: [Float]
    ) {
        self.file = file
        self.tokEmb = tokEmb
        self.encLayers = encLayers
        self.encNorm = encNorm
        self.tokErrHead = tokErrHead
        self.sentErr0 = sentErr0
        self.sentErr2 = sentErr2
        self.decLayers = decLayers
        self.decNorm = decNorm
        self.copyQ = copyQ
        self.copyK = copyK
        self.copyGate = copyGate
        self.invFreq = invFreq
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

        func loadQ(_ name: String, _ rows: Int, _ cols: Int, _ expected: Byk4DType) throws -> QuantWeight {
            let meta = try file.requireTensorMeta(name)
            guard meta.shape == [rows, cols], meta.dtype == expected else {
                throw Byk4Error.invalidFormat("Tensor '\(name)' shape/dtype mismatch")
            }
            return QuantWeight(baseOffset: file.tensorBaseOffset(meta), rows: rows, cols: cols, dtype: meta.dtype)
        }

        func loadVec(_ name: String, _ len: Int) throws -> [Float] {
            let meta = try file.requireTensorMeta(name)
            guard meta.dtype == .fp16 else { throw Byk4Error.invalidFormat("Expected fp16 for '\(name)'") }
            return Byk4Quant.dequantFp16(file.data, baseOffset: file.tensorBaseOffset(meta), count: len)
        }

        func loadLin(_ wName: String, _ bName: String?, _ expRows: Int?, _ expCols: Int) throws -> Fp16Linear {
            let meta = try file.requireTensorMeta(wName)
            guard meta.dtype == .fp16, meta.shape.count == 2, meta.shape[1] == expCols else {
                throw Byk4Error.invalidFormat("Linear '\(wName)' shape/dtype mismatch")
            }
            let rows = meta.shape[0]
            if let er = expRows, er != rows {
                throw Byk4Error.invalidFormat("Linear '\(wName)' rows mismatch")
            }
            let w = Byk4Quant.dequantFp16(file.data, baseOffset: file.tensorBaseOffset(meta), count: rows * expCols)
            let b = try bName.map { try loadVec($0, rows) }
            return Fp16Linear(weight: w, bias: b, rows: rows, cols: expCols)
        }

        let tokEmb = try loadQ("tok_emb.weight", cfg.vocabSize, d, file.header.embQuant)
        var encLayers: [EncLayer] = []
        for i in 0..<cfg.nEnc {
            let p = "enc_layers.\(i)"
            encLayers.append(EncLayer(
                n1: try loadVec("\(p).n1.weight", d),
                qProj: try loadQ("\(p).attn.q_proj.weight", d, d, .q4B128),
                kProj: try loadQ("\(p).attn.k_proj.weight", kvDim, d, .q4B128),
                vProj: try loadQ("\(p).attn.v_proj.weight", kvDim, d, .q4B128),
                oProj: try loadQ("\(p).attn.o_proj.weight", d, d, .q4B128),
                n2: try loadVec("\(p).n2.weight", d),
                w12: try loadQ("\(p).ffn.w12.weight", 2 * ff, d, .q4B128),
                w3: try loadQ("\(p).ffn.w3.weight", d, ff, .q4B128)
            ))
        }
        let encNorm = try loadVec("enc_norm.weight", d)
        let tokErrHead = try loadLin("tok_err_head.weight", "tok_err_head.bias", 1, d)
        let sentErr0 = try loadLin("sent_err_head.0.weight", "sent_err_head.0.bias", nil, 3 * d)
        let sentErr2 = try loadLin("sent_err_head.2.weight", "sent_err_head.2.bias", 1, sentErr0.rows)

        var decLayers: [DecLayer] = []
        for i in 0..<cfg.nDec {
            let p = "dec_layers.\(i)"
            decLayers.append(DecLayer(
                n1: try loadVec("\(p).n1.weight", d),
                selfQ: try loadQ("\(p).self_attn.q_proj.weight", d, d, .q4B128),
                selfK: try loadQ("\(p).self_attn.k_proj.weight", kvDim, d, .q4B128),
                selfV: try loadQ("\(p).self_attn.v_proj.weight", kvDim, d, .q4B128),
                selfO: try loadQ("\(p).self_attn.o_proj.weight", d, d, .q4B128),
                n2: try loadVec("\(p).n2.weight", d),
                crossQ: try loadQ("\(p).cross_attn.q_proj.weight", d, d, .q4B128),
                crossK: try loadQ("\(p).cross_attn.k_proj.weight", kvDim, d, .q4B128),
                crossV: try loadQ("\(p).cross_attn.v_proj.weight", kvDim, d, .q4B128),
                crossO: try loadQ("\(p).cross_attn.o_proj.weight", d, d, .q4B128),
                n3: try loadVec("\(p).n3.weight", d),
                w12: try loadQ("\(p).ffn.w12.weight", 2 * ff, d, .q4B128),
                w3: try loadQ("\(p).ffn.w3.weight", d, ff, .q4B128)
            ))
        }
        let decNorm = try loadVec("dec_norm.weight", d)
        let copyQ = try loadLin("copy_q.weight", nil, d, d)
        let copyK = try loadLin("copy_k.weight", nil, d, d)
        let copyGate = try loadLin("copy_gate.weight", "copy_gate.bias", 1, 2 * d)

        let half = cfg.headDim / 2
        var invFreq = [Float](repeating: 0, count: half)
        for i in 0..<half {
            invFreq[i] = Float(1.0 / pow(10000.0, Double(2 * i) / Double(cfg.headDim)))
        }

        return ByakaranModel(
            file: file,
            tokEmb: tokEmb,
            encLayers: encLayers,
            encNorm: encNorm,
            tokErrHead: tokErrHead,
            sentErr0: sentErr0,
            sentErr2: sentErr2,
            decLayers: decLayers,
            decNorm: decNorm,
            copyQ: copyQ,
            copyK: copyK,
            copyGate: copyGate,
            invFreq: invFreq
        )
    }

    public func resolveGatePolicy(_ opts: ByakaranCorrectionOptions) -> ByakaranGatePolicy {
        if let ov = opts.gateOverride { return ov }
        if let preset = opts.preset {
            if let p = file.header.gatePresets[preset] { return p }
            if let p = Self.defaultV01GatePresets[preset] { return p }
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
        let srcIds = tokenizer.encodeWrapped(
            text,
            bosId: cfg.bosId,
            eosId: cfg.eosId,
            maxInputTokens: max(1, cfg.maxLen - 2)
        )
        let idRes = correctIds(srcIds, opts: opts)

        let decoded: String
        let dstSpans: [(Int, Int)]
        if idRes.earlyExit {
            decoded = text
            dstSpans = []
        } else {
            let pair = tokenizer.decodeWithSpans(idRes.outIds, skipSpecial: true)
            decoded = pair.0
            dstSpans = pair.1
        }

        let verified: String
        let diffReport: ByakaranWordDiffReport?
        if opts.verifyWordDiffs {
            if idRes.earlyExit || decoded == text {
                diffReport = ByakaranWordDiffReport.unchanged(decoded)
                verified = decoded
            } else {
                let contentSrcIds = stripSpecialIds(srcIds)
                let srcSpans = tokenizer.tokenByteSpansInText(text, contentIds: contentSrcIds)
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
                    srcText: text,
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

        let finalText = opts.applyGuard ? ByakaranGuard.byakaranGuard(verified) : verified
        return ByakaranTextResult(
            text: finalText,
            sentProb: idRes.sentProb,
            maxTokProb: idRes.maxTokProb,
            earlyExit: idRes.earlyExit,
            passes: idRes.passes,
            diffReport: diffReport
        )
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
        var sum: Float = 0
        for i in 0..<len {
            let e = exp(x[i] - m)
            x[i] = e
            sum += e
        }
        let inv = sum > 0 ? 1.0 / sum : 0
        for i in 0..<len { x[i] *= inv }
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
                        let kOff = u * kvDim + kvi * headDim
                        var dot: Float = 0
                        for j in 0..<headDim { dot += q[qOff + j] * k[kOff + j] }
                        scores[u] = dot * invScale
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
            tokErrHead.forward(enc, xOff: t * d, out: &single, outOff: 0)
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

        var hidden = [Float](repeating: 0, count: sentErr0.rows)
        sentErr0.forward(feat, xOff: 0, out: &hidden, outOff: 0)
        for j in 0..<hidden.count { hidden[j] = Self.silu(hidden[j]) }
        var sentLogit = [Float](repeating: 0, count: 1)
        sentErr2.forward(hidden, xOff: 0, out: &sentLogit, outOff: 0)
        return (Self.sigmoid(sentLogit[0]), maxTok, tokProbs)
    }

    // MARK: - KV-cached greedy decoder + Pointer-Generator copy gate

    private struct DecodeOut {
        let outIds: [Int]
        let stepPCopy: [Float]
        let stepTop1Margin: [Float]
    }

    private func decodeGreedy(enc: [Float], srcIds: [Int], maxNewTokens: Int) -> DecodeOut {
        let cfg = file.header.config
        let s = srcIds.count
        let d = cfg.d
        let vSize = cfg.vocabSize
        let nHeads = cfg.nHeads
        let nKv = cfg.nKvHeads
        let headDim = cfg.headDim
        let kvDim = cfg.kvDim
        let ff = cfg.ff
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
            copyK.forward(enc, xOff: t * d, out: &copyKeys, outOff: t * d)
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
            copyQ.forward(norm, xOff: 0, out: &copyQuery, outOff: 0)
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
            copyGate.forward(gateIn, xOff: 0, out: &gateOut, outOff: 0)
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

/// Builder for creating valid `.byk4` v1 binary buffers in Swift unit tests.
public final class Byk4Builder {
    private let modelVersion: String
    private let embQuant: Byk4DType
    private let config: ByakaranConfig
    private let gatePolicy: ByakaranGatePolicy
    private let gatePresets: [String: ByakaranGatePolicy]
    private var tensors: [[String: Any]] = []
    private var payload = Data()

    public init(
        modelVersion: String = "v0.1",
        embQuant: Byk4DType = .q8_0,
        config: ByakaranConfig,
        gatePolicy: ByakaranGatePolicy = ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.35),
        gatePresets: [String: ByakaranGatePolicy] = ByakaranModel.defaultV01GatePresets
    ) {
        self.modelVersion = modelVersion
        self.embQuant = embQuant
        self.config = config
        self.gatePolicy = gatePolicy
        self.gatePresets = gatePresets
    }

    public func addTensor(name: String, shape: [Int], dtype: Byk4DType, data: Data) {
        let aligned = Byk4File.alignUp(payload.count, Byk4File.alignment)
        if aligned > payload.count {
            payload.append(Data(count: aligned - payload.count))
        }
        let offset = payload.count
        payload.append(data)
        tensors.append([
            "name": name,
            "shape": shape,
            "dtype": dtype.rawValue,
            "block_size": dtype.blockSize,
            "offset": offset,
            "nbytes": data.count,
        ])
    }

    public func finish() throws -> Data {
        func policyDict(_ p: ByakaranGatePolicy) -> [String: Any] {
            var d: [String: Any] = ["mode": p.mode.rawValue, "sent_threshold": p.sentThreshold]
            if let m = p.maxTokThreshold { d["max_tok_threshold"] = m }
            if let w = p.weight { d["weight"] = w }
            return d
        }
        let cfgObj = try JSONSerialization.jsonObject(with: JSONEncoder().encode(config))
        var presetsDict: [String: Any] = [:]
        for (k, v) in gatePresets { presetsDict[k] = policyDict(v) }

        let headerDict: [String: Any] = [
            "format": "byk4",
            "model_version": modelVersion,
            "emb_quant": embQuant.rawValue,
            "weight_tying": ["lm_head.weight": "tok_emb.weight"],
            "config": cfgObj,
            "gate_policy": policyDict(gatePolicy),
            "gate_presets": presetsDict,
            "tensors": tensors,
        ]
        let headerJson = try JSONSerialization.data(withJSONObject: headerDict)
        let payloadBase = Byk4File.alignUp(12 + headerJson.count, Byk4File.alignment)

        var out = Data(capacity: payloadBase + payload.count)
        out.append(contentsOf: Byk4File.magic)
        var ver = Byk4File.formatVersion.littleEndian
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
