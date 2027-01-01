import Foundation
#if canImport(Accelerate)
import Accelerate
#endif

/// Thrown from inside a long inference computation when superseded by a newer keystroke.
public struct TlmStaleError: Error, Sendable {
    public init() {}
}

/// Neural layer abstraction matching `TlmEngine.kt`'s `Neural` interface.
public protocol TlmNeuralProtocol: AnyObject {
    var stale: (() -> Bool)? { get set }
    func encode(word: String, lang: String) throws -> Any
    func score(enc: Any, cands: [String]) throws -> [Float]
    func beam(enc: Any, k: Int) throws -> [(String, Float)]
}

/// Stage-2 context scorer protocol matching `TlmEngine.kt`'s `CtxScorer`.
public protocol TlmCtxScorerProtocol: AnyObject {
    var vocab: [String: Int] { get }
    func score(win: [Int], cand: [Int]) -> [Float]
}

public enum TlmWeightsError: Error, CustomStringConvertible {
    case badMagic
    case truncated
    case missingTensor(String)
    case unsupportedVersion(UInt32)
    case unsupportedFormat(String)
    case unsupportedTensorType(UInt32, String)
    case invalidLayout(String)

    public var description: String {
        switch self {
        case .badMagic: return "Bad weight file magic header"
        case .truncated: return "Truncated weight file"
        case .missingTensor(let name): return "Missing tensor: \(name)"
        case .unsupportedVersion(let version): return "Unsupported GGUF version: \(version)"
        case .unsupportedFormat(let detail): return "Unsupported weight format: \(detail)"
        case .unsupportedTensorType(let type, let name): return "Unsupported GGML tensor type \(type) for \(name)"
        case .invalidLayout(let detail): return "Invalid weight layout: \(detail)"
        }
    }
}

/// Metadata for a tensor inside a memory-mapped `*.gguf` file.
/// `kind == 0`: raw float32 (`f` populated)
/// `kind == 1`: single-scale int8 (`qOffset` points directly into mmap'd `Data`, zero heap copy)
/// `kind == 2`: per-row-scale int8 (`qOffset` points directly into mmap'd `Data`, `rowScale` holds per-row scales)
final class TlmTensor {
    let dims: [Int]
    let kind: UInt8
    let f: [Float]?
    let scale: Float
    let rowScale: [Float]?
    let qOffset: Int
    let count: Int

    init(dims: [Int], kind: UInt8, f: [Float]?, scale: Float, rowScale: [Float]?, qOffset: Int, count: Int) {
        self.dims = dims
        self.kind = kind
        self.f = f
        self.scale = scale
        self.rowScale = rowScale
        self.qOffset = qOffset
        self.count = count
    }
}

/// Memory-mapped reader for packed `*.gguf` (GGUF v2/v3) weight files.
final class TlmWeights {
    let data: Data
    private var tensors: [String: TlmTensor] = [:]

    init(data: Data) throws {
        self.data = data
        try data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else {
                throw TlmWeightsError.truncated
            }
            let total = raw.count
            guard total >= 4 else { throw TlmWeightsError.truncated }
            if base[0] == 0x47, base[1] == 0x47, base[2] == 0x55, base[3] == 0x46 { // "GGUF"
                try parseGguf(base: base, total: total)
            } else {
                throw TlmWeightsError.badMagic
            }
        }
    }

    private func parseGguf(base: UnsafePointer<UInt8>, total: Int) throws {
        guard total >= 24 else { throw TlmWeightsError.truncated }
        var pos = 4 // skip "GGUF"

        func readUInt32LE() throws -> UInt32 {
            guard pos <= total - 4 else { throw TlmWeightsError.truncated }
            let v = UInt32(base[pos])
                | (UInt32(base[pos + 1]) << 8)
                | (UInt32(base[pos + 2]) << 16)
                | (UInt32(base[pos + 3]) << 24)
            pos += 4
            return v
        }

        func readInt32LE() throws -> Int32 {
            Int32(bitPattern: try readUInt32LE())
        }

        func readUInt64LE() throws -> UInt64 {
            guard pos <= total - 8 else { throw TlmWeightsError.truncated }
            var v: UInt64 = 0
            for i in 0..<8 {
                v |= UInt64(base[pos + i]) << UInt64(i * 8)
            }
            pos += 8
            return v
        }

        func readIntExact(_ v: UInt64) throws -> Int {
            guard let i = Int(exactly: v), i >= 0 else { throw TlmWeightsError.truncated }
            return i
        }

        func skipBytes(_ count: Int) throws {
            guard count >= 0, count <= total - pos else { throw TlmWeightsError.truncated }
            pos += count
        }

        func readString() throws -> String {
            let len = try readIntExact(try readUInt64LE())
            guard len <= total - pos else { throw TlmWeightsError.truncated }
            let bytes = UnsafeBufferPointer(start: base.advanced(by: pos), count: len)
            pos += len
            return String(decoding: bytes, as: UTF8.self)
        }

        func skipValue(_ vtype: UInt32, depth: Int = 0) throws {
            guard depth <= 16 else {
                throw TlmWeightsError.unsupportedFormat("Nested GGUF array depth exceeded")
            }
            switch vtype {
            case 0, 1, 7: // UINT8, INT8, BOOL
                try skipBytes(1)
            case 2, 3: // UINT16, INT16
                try skipBytes(2)
            case 4, 5, 6: // UINT32, INT32, FLOAT32
                try skipBytes(4)
            case 8: // STRING
                let len = try readIntExact(try readUInt64LE())
                try skipBytes(len)
            case 9: // ARRAY
                let elemType = try readUInt32LE()
                let count = try readIntExact(try readUInt64LE())
                for _ in 0..<count {
                    try skipValue(elemType, depth: depth + 1)
                }
            case 10, 11, 12: // UINT64, INT64, FLOAT64
                try skipBytes(8)
            default:
                throw TlmWeightsError.unsupportedFormat("Unsupported GGUF KV type \(vtype)")
            }
        }

        let version = try readUInt32LE()
        guard version == 2 || version == 3 else {
            throw TlmWeightsError.unsupportedVersion(version)
        }
        let tensorCount = try readIntExact(try readUInt64LE())
        let kvCount = try readIntExact(try readUInt64LE())
        guard tensorCount <= 100_000, kvCount <= 100_000 else {
            throw TlmWeightsError.truncated
        }

        var alignment = 32
        for _ in 0..<kvCount {
            let key = try readString()
            let vtype = try readUInt32LE()
            if key == "general.alignment" && vtype == 4 {
                let rawAlign = try readUInt32LE()
                alignment = max(1, Int(rawAlign))
            } else if key == "general.alignment" && vtype == 5 {
                let rawAlign = try readInt32LE()
                alignment = max(1, Int(rawAlign))
            } else {
                try skipValue(vtype)
            }
        }

        struct GgufEntry {
            let name: String
            let dims: [Int]
            let ggmlType: UInt32
            let offset: Int
            let count: Int
        }

        var entries: [GgufEntry] = []
        entries.reserveCapacity(tensorCount)
        for _ in 0..<tensorCount {
            let name = try readString()
            let nd = try readUInt32LE()
            guard nd <= 4 else {
                throw TlmWeightsError.invalidLayout("Unsupported tensor rank \(nd) for \(name)")
            }
            var ne: [Int] = []
            ne.reserveCapacity(Int(nd))
            var count = 1
            for _ in 0..<nd {
                let dim = try readIntExact(try readUInt64LE())
                let (nextCount, overflow) = count.multipliedReportingOverflow(by: dim)
                guard !overflow else { throw TlmWeightsError.truncated }
                count = nextCount
                ne.append(dim)
            }
            // GGUF stores dims innermost-first [ne0, ne1]; reverse 2D tensors to row-major [rows, cols].
            let dims = (nd == 2) ? [ne[1], ne[0]] : ne
            let ggmlType = try readUInt32LE()
            let offset = try readIntExact(try readUInt64LE())
            entries.append(GgufEntry(name: name, dims: dims, ggmlType: ggmlType, offset: offset, count: count))
        }

        let (alignSum, alignOverflow) = pos.addingReportingOverflow(alignment - 1)
        guard !alignOverflow else { throw TlmWeightsError.truncated }
        let dataStart = (alignSum / alignment) * alignment
        guard dataStart <= total else { throw TlmWeightsError.truncated }

        tensors.reserveCapacity(tensorCount)
        var scales: [String: [Float]] = [:]
        var rawI8: [(GgufEntry, Int)] = []

        for entry in entries {
            guard entry.offset % alignment == 0 else {
                throw TlmWeightsError.invalidLayout("Unaligned tensor offset \(entry.offset) for \(entry.name)")
            }
            let (tensorPos, posOverflow) = dataStart.addingReportingOverflow(entry.offset)
            guard !posOverflow, tensorPos <= total else { throw TlmWeightsError.truncated }

            switch entry.ggmlType {
            case 0: // GGML_TYPE_F32
                let (bytesNeeded, byteOverflow) = entry.count.multipliedReportingOverflow(by: 4)
                guard !byteOverflow, bytesNeeded <= total - tensorPos else {
                    throw TlmWeightsError.truncated
                }
                var floats = [Float](repeating: 0, count: entry.count)
                floats.withUnsafeMutableBytes { dst in
                    if let dstBase = dst.baseAddress, bytesNeeded > 0 {
                        memcpy(dstBase, base.advanced(by: tensorPos), bytesNeeded)
                    }
                }
                if entry.name.hasSuffix(".scale") {
                    let baseName = String(entry.name.dropLast(".scale".count))
                    scales[baseName] = floats
                } else {
                    tensors[entry.name] = TlmTensor(
                        dims: entry.dims,
                        kind: 0,
                        f: floats,
                        scale: 1,
                        rowScale: nil,
                        qOffset: 0,
                        count: entry.count
                    )
                }
            case 24: // GGML_TYPE_I8
                guard entry.count <= total - tensorPos else {
                    throw TlmWeightsError.truncated
                }
                rawI8.append((entry, tensorPos))
            default:
                throw TlmWeightsError.unsupportedTensorType(entry.ggmlType, entry.name)
            }
        }

        for (entry, tensorPos) in rawI8 {
            let baseName: String
            if entry.name.hasSuffix(".weight") {
                baseName = String(entry.name.dropLast(".weight".count))
            } else {
                baseName = entry.name
            }
            guard let sc = scales[baseName], !sc.isEmpty else {
                throw TlmWeightsError.missingTensor("\(baseName).scale")
            }
            if sc.count == 1 {
                tensors[entry.name] = TlmTensor(
                    dims: entry.dims,
                    kind: 1,
                    f: nil,
                    scale: sc[0],
                    rowScale: nil,
                    qOffset: tensorPos,
                    count: entry.count
                )
            } else {
                guard let rows = entry.dims.first, sc.count == rows else {
                    throw TlmWeightsError.invalidLayout("Row scale count \(sc.count) does not match rows for \(entry.name)")
                }
                tensors[entry.name] = TlmTensor(
                    dims: entry.dims,
                    kind: 2,
                    f: nil,
                    scale: 1,
                    rowScale: sc,
                    qOffset: tensorPos,
                    count: entry.count
                )
            }
        }

        // Alias GGUF tensor names expected by SwiftCtx.
        if let embTensor = tensors["emb.weight"], tensors["emb"] == nil {
            tensors["emb"] = embTensor
        }
        if let posTensor = tensors["pos.weight"], tensors["pos"] == nil {
            tensors["pos"] = posTensor
        }
    }

    convenience init(contentsOf url: URL) throws {
        let mapped = try Data(contentsOf: url, options: .mappedIfSafe)
        try self.init(data: mapped)
    }

    func get(_ name: String) throws -> TlmTensor {
        guard let t = tensors[name] else { throw TlmWeightsError.missingTensor(name) }
        return t
    }

    func has(_ name: String) -> Bool {
        tensors[name] != nil
    }

    /// Returns a dense `[Float]` for small tensors (embeddings, biases, norms).
    func f(_ name: String) throws -> [Float] {
        let t = try get(name)
        if let floats = t.f { return floats }
        if t.kind == 1 {
            var out = [Float](repeating: 0, count: t.count)
            let s = t.scale
            let off = t.qOffset
            data.withUnsafeBytes { raw in
                guard let base = raw.baseAddress?.assumingMemoryBound(to: Int8.self).advanced(by: off) else { return }
                #if canImport(Accelerate)
                vDSP_vflt8(base, 1, &out, 1, vDSP_Length(t.count))
                var scaleVal = s
                vDSP_vsmul(out, 1, &scaleVal, &out, 1, vDSP_Length(t.count))
                #else
                for i in 0..<t.count {
                    out[i] = Float(base[i]) * s
                }
                #endif
            }
            return out
        }
        throw TlmWeightsError.missingTensor(name)
    }

    func lin(_ prefix: String) throws -> TlmLin {
        let w = try get("\(prefix).weight")
        let b = try f("\(prefix).bias")
        return TlmLin(data: data, weight: w, bias: b)
    }

    func norm(_ prefix: String) throws -> TlmLNorm {
        let g = try f("\(prefix).weight")
        let b = try f("\(prefix).bias")
        return TlmLNorm(g: g, b: b)
    }
}

/// Linear layer `y = W x + b` operating directly over memory-mapped int8 (or float32) weights.
final class TlmLin {
    static let tileRows = 64

    // Lightweight internal counters for verifying int8 dequantization pass counts in tests.
    static var trackDequantization: Bool = false
    static var dequantizedInt8Elements: Int = 0
    static var dequantizedInt8Rows: Int = 0
    static var int8ProjectionCalls: Int = 0

    static func resetDequantizationCounters() {
        dequantizedInt8Elements = 0
        dequantizedInt8Rows = 0
        int8ProjectionCalls = 0
    }

    private let data: Data
    private let qOffset: Int
    private let scale: Float
    private let floatWeights: [Float]?
    private let bias: [Float]
    let nOut: Int
    let nIn: Int

    init(data: Data, weight: TlmTensor, bias: [Float]) {
        self.data = data
        self.qOffset = weight.qOffset
        self.scale = weight.scale
        self.floatWeights = weight.f
        self.bias = bias
        self.nOut = weight.dims[0]
        self.nIn = weight.dims[1]
    }

    func mv(_ x: [Float], _ xo: Int, _ y: inout [Float], _ yo: Int, rowScratch: inout [Float]) {
        let nIn = self.nIn
        let nOut = self.nOut
        if let wf = floatWeights {
            wf.withUnsafeBufferPointer { wBuf in
                x.withUnsafeBufferPointer { xBuf in
                    guard let wBase = wBuf.baseAddress, let xPtr = xBuf.baseAddress?.advanced(by: xo) else { return }
                    for o in 0..<nOut {
                        let wRow = wBase.advanced(by: o * nIn)
                        #if canImport(Accelerate)
                        var dot: Float = 0
                        vDSP_dotpr(wRow, 1, xPtr, 1, &dot, vDSP_Length(nIn))
                        y[yo + o] = bias[o] + dot
                        #else
                        y[yo + o] = bias[o] + TlmNn.dotPtr(wRow, xPtr, nIn)
                        #endif
                    }
                }
            }
            return
        }

        // Memory-mapped int8 fast path (zero dirty weight RAM).
        if TlmLin.trackDequantization {
            TlmLin.dequantizedInt8Elements += nOut * nIn
            TlmLin.dequantizedInt8Rows += nOut
            TlmLin.int8ProjectionCalls += 1
        }
        let qOff = self.qOffset
        let sc = self.scale
        data.withUnsafeBytes { raw in
            guard let qBase = raw.baseAddress?.assumingMemoryBound(to: Int8.self).advanced(by: qOff) else { return }
            x.withUnsafeBufferPointer { xBuf in
                guard let xPtr = xBuf.baseAddress?.advanced(by: xo) else { return }
                #if canImport(Accelerate)
                if rowScratch.count < nIn {
                    rowScratch = [Float](repeating: 0, count: nIn)
                }
                rowScratch.withUnsafeMutableBufferPointer { sBuf in
                    guard let sPtr = sBuf.baseAddress else { return }
                    for o in 0..<nOut {
                        vDSP_vflt8(qBase.advanced(by: o * nIn), 1, sPtr, 1, vDSP_Length(nIn))
                        var dot: Float = 0
                        vDSP_dotpr(sPtr, 1, xPtr, 1, &dot, vDSP_Length(nIn))
                        y[yo + o] = bias[o] + dot * sc
                    }
                }
                #else
                let n8 = nIn & ~7
                for o in 0..<nOut {
                    let row = qBase.advanced(by: o * nIn)
                    var acc0 = SIMD4<Float>.zero
                    var acc1 = SIMD4<Float>.zero
                    var i = 0
                    while i < n8 {
                        let w0 = SIMD4<Float>(Float(row[i]), Float(row[i + 1]), Float(row[i + 2]), Float(row[i + 3]))
                        let x0 = SIMD4<Float>(xPtr[i], xPtr[i + 1], xPtr[i + 2], xPtr[i + 3])
                        acc0 += w0 * x0
                        let w1 = SIMD4<Float>(Float(row[i + 4]), Float(row[i + 5]), Float(row[i + 6]), Float(row[i + 7]))
                        let x1 = SIMD4<Float>(xPtr[i + 4], xPtr[i + 5], xPtr[i + 6], xPtr[i + 7])
                        acc1 += w1 * x1
                        i += 8
                    }
                    let sumVec = acc0 + acc1
                    var dot = (sumVec[0] + sumVec[1]) + (sumVec[2] + sumVec[3])
                    while i < nIn {
                        dot += Float(row[i]) * xPtr[i]
                        i += 1
                    }
                    y[yo + o] = bias[o] + dot * sc
                }
                #endif
            }
        }
    }

    /// Batched linear projection `Y = X * W^T + b` for `batch` contiguous input vectors of width `nIn`.
    /// On Accelerate platforms, memory-mapped int8 weights are dequantized in reusable strips of
    /// `tileRows` output rows via `vDSP_vflt8` and multiplied against all `batch` vectors with `cblas_sgemm`.
    func mm(
        _ x: [Float], _ xo: Int,
        batch: Int,
        _ y: inout [Float], _ yo: Int,
        stripScratch: inout [Float]
    ) {
        guard batch > 0 else { return }
        let nIn = self.nIn
        let nOut = self.nOut
        guard nIn > 0, nOut > 0 else { return }

        if let wf = floatWeights {
            wf.withUnsafeBufferPointer { wBuf in
                x.withUnsafeBufferPointer { xBuf in
                    y.withUnsafeMutableBufferPointer { yBuf in
                        bias.withUnsafeBufferPointer { bBuf in
                            guard let wBase = wBuf.baseAddress,
                                  let xPtr = xBuf.baseAddress?.advanced(by: xo),
                                  let yPtr = yBuf.baseAddress?.advanced(by: yo),
                                  let bPtr = bBuf.baseAddress else { return }
                            #if canImport(Accelerate)
                            let biasBytes = nOut * MemoryLayout<Float>.size
                            for b in 0..<batch {
                                memcpy(yPtr.advanced(by: b * nOut), bPtr, biasBytes)
                            }
                            cblas_sgemm(
                                CblasRowMajor,
                                CblasNoTrans,
                                CblasTrans,
                                Int32(batch),
                                Int32(nOut),
                                Int32(nIn),
                                1.0,
                                xPtr,
                                Int32(nIn),
                                wBase,
                                Int32(nIn),
                                1.0,
                                yPtr,
                                Int32(nOut)
                            )
                            #else
                            for b in 0..<batch {
                                let xRow = xPtr.advanced(by: b * nIn)
                                let yRow = yPtr.advanced(by: b * nOut)
                                for o in 0..<nOut {
                                    yRow[o] = bPtr[o] + TlmNn.dotPtr(wBase.advanced(by: o * nIn), xRow, nIn)
                                }
                            }
                            #endif
                        }
                    }
                }
            }
            return
        }

        // Memory-mapped int8 tiled fast path (zero persistent dirty weight RAM).
        let tileRows = Self.tileRows
        let neededScratch = min(tileRows, nOut) * nIn
        if stripScratch.count < neededScratch {
            stripScratch = [Float](repeating: 0, count: neededScratch)
        }
        if TlmLin.trackDequantization {
            TlmLin.dequantizedInt8Elements += nOut * nIn
            TlmLin.dequantizedInt8Rows += nOut
            TlmLin.int8ProjectionCalls += 1
        }
        let qOff = self.qOffset
        let sc = self.scale
        data.withUnsafeBytes { raw in
            guard let qBase = raw.baseAddress?.assumingMemoryBound(to: Int8.self).advanced(by: qOff) else { return }
            x.withUnsafeBufferPointer { xBuf in
                y.withUnsafeMutableBufferPointer { yBuf in
                    bias.withUnsafeBufferPointer { bBuf in
                        stripScratch.withUnsafeMutableBufferPointer { sBuf in
                            guard let xPtr = xBuf.baseAddress?.advanced(by: xo),
                                  let yPtr = yBuf.baseAddress?.advanced(by: yo),
                                  let bPtr = bBuf.baseAddress,
                                  let sPtr = sBuf.baseAddress else { return }
                            #if canImport(Accelerate)
                            let biasBytes = nOut * MemoryLayout<Float>.size
                            for b in 0..<batch {
                                memcpy(yPtr.advanced(by: b * nOut), bPtr, biasBytes)
                            }
                            var rowStart = 0
                            while rowStart < nOut {
                                let stripRows = min(tileRows, nOut - rowStart)
                                let count = stripRows * nIn
                                vDSP_vflt8(qBase.advanced(by: rowStart * nIn), 1, sPtr, 1, vDSP_Length(count))
                                cblas_sgemm(
                                    CblasRowMajor,
                                    CblasNoTrans,
                                    CblasTrans,
                                    Int32(batch),
                                    Int32(stripRows),
                                    Int32(nIn),
                                    sc,
                                    xPtr,
                                    Int32(nIn),
                                    sPtr,
                                    Int32(nIn),
                                    1.0,
                                    yPtr.advanced(by: rowStart),
                                    Int32(nOut)
                                )
                                rowStart += stripRows
                            }
                            #else
                            let n4 = nIn & ~3
                            let n8 = nIn & ~7
                            var rowStart = 0
                            while rowStart < nOut {
                                let stripRows = min(tileRows, nOut - rowStart)
                                let count = stripRows * nIn
                                let qStrip = qBase.advanced(by: rowStart * nIn)
                                for idx in 0..<count {
                                    sPtr[idx] = Float(qStrip[idx])
                                }
                                for r in 0..<stripRows {
                                    let wRow = sPtr.advanced(by: r * nIn)
                                    let outCol = rowStart + r
                                    let biasVal = bPtr[outCol]
                                    var b = 0
                                    while b + 3 < batch {
                                        let x0 = xPtr.advanced(by: b * nIn)
                                        let x1 = xPtr.advanced(by: (b + 1) * nIn)
                                        let x2 = xPtr.advanced(by: (b + 2) * nIn)
                                        let x3 = xPtr.advanced(by: (b + 3) * nIn)
                                        var acc0 = SIMD4<Float>.zero
                                        var acc1 = SIMD4<Float>.zero
                                        var acc2 = SIMD4<Float>.zero
                                        var acc3 = SIMD4<Float>.zero
                                        var i = 0
                                        while i < n4 {
                                            let wv = SIMD4<Float>(wRow[i], wRow[i + 1], wRow[i + 2], wRow[i + 3])
                                            acc0 += wv * SIMD4<Float>(x0[i], x0[i + 1], x0[i + 2], x0[i + 3])
                                            acc1 += wv * SIMD4<Float>(x1[i], x1[i + 1], x1[i + 2], x1[i + 3])
                                            acc2 += wv * SIMD4<Float>(x2[i], x2[i + 1], x2[i + 2], x2[i + 3])
                                            acc3 += wv * SIMD4<Float>(x3[i], x3[i + 1], x3[i + 2], x3[i + 3])
                                            i += 4
                                        }
                                        var d0 = (acc0[0] + acc0[1]) + (acc0[2] + acc0[3])
                                        var d1 = (acc1[0] + acc1[1]) + (acc1[2] + acc1[3])
                                        var d2 = (acc2[0] + acc2[1]) + (acc2[2] + acc2[3])
                                        var d3 = (acc3[0] + acc3[1]) + (acc3[2] + acc3[3])
                                        while i < nIn {
                                            let w = wRow[i]
                                            d0 += w * x0[i]
                                            d1 += w * x1[i]
                                            d2 += w * x2[i]
                                            d3 += w * x3[i]
                                            i += 1
                                        }
                                        yPtr[b * nOut + outCol] = biasVal + d0 * sc
                                        yPtr[(b + 1) * nOut + outCol] = biasVal + d1 * sc
                                        yPtr[(b + 2) * nOut + outCol] = biasVal + d2 * sc
                                        yPtr[(b + 3) * nOut + outCol] = biasVal + d3 * sc
                                        b += 4
                                    }
                                    while b < batch {
                                        let xRow = xPtr.advanced(by: b * nIn)
                                        var acc0 = SIMD4<Float>.zero
                                        var acc1 = SIMD4<Float>.zero
                                        var i = 0
                                        while i < n8 {
                                            let w0 = SIMD4<Float>(wRow[i], wRow[i + 1], wRow[i + 2], wRow[i + 3])
                                            let x0 = SIMD4<Float>(xRow[i], xRow[i + 1], xRow[i + 2], xRow[i + 3])
                                            acc0 += w0 * x0
                                            let w1 = SIMD4<Float>(wRow[i + 4], wRow[i + 5], wRow[i + 6], wRow[i + 7])
                                            let x1 = SIMD4<Float>(xRow[i + 4], xRow[i + 5], xRow[i + 6], xRow[i + 7])
                                            acc1 += w1 * x1
                                            i += 8
                                        }
                                        let sumVec = acc0 + acc1
                                        var dot = (sumVec[0] + sumVec[1]) + (sumVec[2] + sumVec[3])
                                        while i < nIn {
                                            dot += wRow[i] * xRow[i]
                                            i += 1
                                        }
                                        yPtr[b * nOut + outCol] = biasVal + dot * sc
                                        b += 1
                                    }
                                }
                                rowStart += stripRows
                            }
                            #endif
                        }
                    }
                }
            }
        }
    }
}

/// Layer normalization matching `LNorm` in `TlmNet.kt`.
final class TlmLNorm {
    private let g: [Float]
    private let b: [Float]
    private let n: Int

    init(g: [Float], b: [Float]) {
        self.g = g
        self.b = b
        self.n = g.count
    }

    func apply(_ x: [Float], _ xo: Int, _ y: inout [Float], _ yo: Int) {
        let n = self.n
        #if canImport(Accelerate)
        x.withUnsafeBufferPointer { xBuf in
            guard let xPtr = xBuf.baseAddress?.advanced(by: xo) else { return }
            var mu: Float = 0
            vDSP_meanv(xPtr, 1, &mu, vDSP_Length(n))
            var negMu = -mu
            y.withUnsafeMutableBufferPointer { yBuf in
                guard let yPtr = yBuf.baseAddress?.advanced(by: yo) else { return }
                vDSP_vsadd(xPtr, 1, &negMu, yPtr, 1, vDSP_Length(n))
                var sqSum: Float = 0
                vDSP_svesq(yPtr, 1, &sqSum, vDSP_Length(n))
                var inv = 1.0 / sqrtf(sqSum / Float(n) + 1e-5)
                vDSP_vsmul(yPtr, 1, &inv, yPtr, 1, vDSP_Length(n))
                vDSP_vma(yPtr, 1, g, 1, b, 1, yPtr, 1, vDSP_Length(n))
            }
        }
        #else
        var mu: Float = 0
        for i in 0..<n { mu += x[xo + i] }
        mu /= Float(n)
        var v: Float = 0
        for i in 0..<n {
            let d = x[xo + i] - mu
            v += d * d
        }
        let inv = 1.0 / sqrtf(v / Float(n) + 1e-5)
        for i in 0..<n {
            y[yo + i] = (x[xo + i] - mu) * inv * g[i] + b[i]
        }
        #endif
    }
}

/// Math primitives (GELU lookup table, SIMD/vDSP dot product, multi-head attention).
enum TlmNn {
    private static func erfApprox(_ x: Float) -> Float {
        let s: Float = x < 0 ? -1 : 1
        let a: Float = x < 0 ? -x : x
        let t: Float = 1 / (1 + 0.3275911 * a)
        let poly = (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t
        let y = 1 - poly * expf(-a * a)
        return s * y
    }

    private static func geluExact(_ x: Float) -> Float {
        0.5 * x * (1 + erfApprox(x * 0.70710678))
    }

    private static let gRange: Float = 8.0
    private static let gRes: Float = 64.0
    private static let geluTable: [Float] = {
        let count = Int(2 * gRange * gRes) + 2
        return (0..<count).map { geluExact(Float($0) / gRes - gRange) }
    }()

    @inline(__always)
    static func gelu(_ x: Float) -> Float {
        if x >= gRange { return x }
        if x <= -gRange { return 0 }
        let p = (x + gRange) * gRes
        let i = Int(p)
        let f = p - Float(i)
        let t0 = geluTable[i]
        return t0 + (geluTable[i + 1] - t0) * f
    }

    static func geluInPlace(_ a: inout [Float], _ n: Int) {
        for i in 0..<n {
            a[i] = gelu(a[i])
        }
    }

    @inline(__always)
    static func dotPtr(_ a: UnsafePointer<Float>, _ b: UnsafePointer<Float>, _ n: Int) -> Float {
        #if canImport(Accelerate)
        var res: Float = 0
        vDSP_dotpr(a, 1, b, 1, &res, vDSP_Length(n))
        return res
        #else
        var acc0 = SIMD4<Float>.zero
        var i = 0
        let n4 = n & ~3
        while i < n4 {
            let va = SIMD4<Float>(a[i], a[i + 1], a[i + 2], a[i + 3])
            let vb = SIMD4<Float>(b[i], b[i + 1], b[i + 2], b[i + 3])
            acc0 += va * vb
            i += 4
        }
        var s = (acc0[0] + acc0[1]) + (acc0[2] + acc0[3])
        while i < n {
            s += a[i] * b[i]
            i += 1
        }
        return s
        #endif
    }

    static func dot(_ a: [Float], _ ao: Int, _ b: [Float], _ bo: Int, _ n: Int) -> Float {
        a.withUnsafeBufferPointer { aBuf in
            b.withUnsafeBufferPointer { bBuf in
                guard let ap = aBuf.baseAddress?.advanced(by: ao),
                      let bp = bBuf.baseAddress?.advanced(by: bo) else { return 0 }
                return dotPtr(ap, bp, n)
            }
        }
    }

    /// Single-query multi-head attention over `n` keys; optional `skip` masks padding positions.
    static func attend(
        q: [Float], qo: Int,
        k: [Float], v: [Float],
        n: Int,
        out: inout [Float], oo: Int,
        heads: Int, d: Int,
        sc: inout [Float],
        skip: [Bool]? = nil
    ) {
        guard n > 0, heads > 0, d > 0, qo >= 0, oo >= 0 else { return }
        let dk = d / heads
        guard dk > 0 else { return }
        guard q.count >= qo + d,
              k.count >= n * d,
              v.count >= n * d,
              out.count >= oo + d,
              sc.count >= n else { return }
        let scale = 1.0 / sqrtf(Float(dk))
        q.withUnsafeBufferPointer { qBuf in
            k.withUnsafeBufferPointer { kBuf in
                v.withUnsafeBufferPointer { vBuf in
                    out.withUnsafeMutableBufferPointer { oBuf in
                        sc.withUnsafeMutableBufferPointer { scBuf in
                            guard let qBase = qBuf.baseAddress,
                                  let kBase = kBuf.baseAddress,
                                  let vBase = vBuf.baseAddress,
                                  let oBase = oBuf.baseAddress,
                                  let scBase = scBuf.baseAddress else { return }
                            for h in 0..<heads {
                                let ho = h * dk
                                let qHead = qBase.advanced(by: qo + ho)
                                var mx: Float = -3.4e38
                                for j in 0..<n {
                                    if let skip = skip, skip[j] {
                                        scBase[j] = -3.4e38
                                        continue
                                    }
                                    let s = dotPtr(qHead, kBase.advanced(by: j * d + ho), dk) * scale
                                    scBase[j] = s
                                    if s > mx { mx = s }
                                }
                                var z: Float = 0
                                for j in 0..<n {
                                    if let skip = skip, skip[j] {
                                        scBase[j] = 0
                                        continue
                                    }
                                    let e = expf(scBase[j] - mx)
                                    scBase[j] = e
                                    z += e
                                }
                                let inv = 1.0 / z
                                let outHead = oBase.advanced(by: oo + ho)
                                for i in 0..<dk { outHead[i] = 0 }
                                for j in 0..<n {
                                    let p = scBase[j]
                                    if p == 0 { continue }
                                    let vHead = vBase.advanced(by: j * d + ho)
                                    #if canImport(Accelerate)
                                    var pv = p
                                    vDSP_vsma(vHead, 1, &pv, outHead, 1, outHead, 1, vDSP_Length(dk))
                                    #else
                                    for i in 0..<dk {
                                        outHead[i] += p * vHead[i]
                                    }
                                    #endif
                                }
                                for i in 0..<dk { outHead[i] *= inv }
                            }
                        }
                    }
                }
            }
        }
    }
}

/// Stage 1: character-level encoder-decoder Transformer with cached cross- and self-attention.
final class TlmSeq2Seq {
    private struct EncL {
        let n1: TlmLNorm, q: TlmLin, k: TlmLin, v: TlmLin, o: TlmLin, n2: TlmLNorm, fa: TlmLin, fb: TlmLin
    }
    private struct DecL {
        let n1: TlmLNorm, sq: TlmLin, sk: TlmLin, sv: TlmLin, so: TlmLin
        let n2: TlmLNorm, cq: TlmLin, ck: TlmLin, cv: TlmLin, co: TlmLin
        let n3: TlmLNorm, fa: TlmLin, fb: TlmLin
    }

    let d: Int
    private let heads: Int
    private let nEnc: Int
    private let nDec: Int
    let nTgt: Int

    private let se: [Float]
    private let sp: [Float]
    private let te: [Float]
    private let tp: [Float]
    private let ne: TlmLNorm
    private let nd: TlmLNorm
    private let outL: TlmLin
    private let enc: [EncL]
    private let dec: [DecL]
    let maxPos: Int
    private let ffDim: Int
    private let sqrtD: Float

    final class Enc {
        let ids: [Int]
        let crossK: [[Float]]
        let crossV: [[Float]]
        init(ids: [Int], crossK: [[Float]], crossV: [[Float]]) {
            self.ids = ids
            self.crossK = crossK
            self.crossV = crossV
        }
    }

    final class Dec {
        var k: [[Float]]
        var v: [[Float]]
        init(layers: Int, positions: Int, d: Int) {
            self.k = (0..<layers).map { _ in [Float](repeating: 0, count: positions * d) }
            self.v = (0..<layers).map { _ in [Float](repeating: 0, count: positions * d) }
        }
        func copyFrom(_ other: Dec, upTo: Int, d: Int) {
            let count = upTo * d
            for l in 0..<k.count {
                k[l].withUnsafeMutableBufferPointer { dst in
                    other.k[l].withUnsafeBufferPointer { src in
                        if let dp = dst.baseAddress, let sp = src.baseAddress {
                            memcpy(dp, sp, count * MemoryLayout<Float>.size)
                        }
                    }
                }
                v[l].withUnsafeMutableBufferPointer { dst in
                    other.v[l].withUnsafeBufferPointer { src in
                        if let dp = dst.baseAddress, let sp = src.baseAddress {
                            memcpy(dp, sp, count * MemoryLayout<Float>.size)
                        }
                    }
                }
            }
        }
    }

    final class Scr {
        var x: [Float]
        var y: [Float]
        var q: [Float]
        var a: [Float]
        var tmp: [Float]
        var ff: [Float]
        var sc: [Float]
        var rowScratch: [Float]
        let dec: Dec
        var lp: [Float]
        var consumed: [Int]
        var consumedLen: Int = 0

        // Reusable batched decoder scratch buffers (sized on demand for active beam count B <= k).
        var bx: [Float] = []
        var by: [Float] = []
        var bq: [Float] = []
        var bk: [Float] = []
        var bv: [Float] = []
        var ba: [Float] = []
        var btmp: [Float] = []
        var bff: [Float] = []

        init(d: Int, ffDim: Int, nDec: Int, maxPos: Int, nTgt: Int) {
            self.x = [Float](repeating: 0, count: d)
            self.y = [Float](repeating: 0, count: d)
            self.q = [Float](repeating: 0, count: d)
            self.a = [Float](repeating: 0, count: d)
            self.tmp = [Float](repeating: 0, count: d)
            self.ff = [Float](repeating: 0, count: ffDim)
            self.sc = [Float](repeating: 0, count: 64)
            self.rowScratch = [Float](repeating: 0, count: max(d, ffDim))
            self.dec = Dec(layers: nDec, positions: maxPos, d: d)
            self.lp = [Float](repeating: 0, count: maxPos * nTgt)
            self.consumed = [Int](repeating: 0, count: maxPos)
        }

        func ensureBatchCapacity(_ batch: Int, d: Int, ffDim: Int) {
            let bd = batch * d
            if bx.count < bd {
                bx = [Float](repeating: 0, count: bd)
                by = [Float](repeating: 0, count: bd)
                bq = [Float](repeating: 0, count: bd)
                bk = [Float](repeating: 0, count: bd)
                bv = [Float](repeating: 0, count: bd)
                ba = [Float](repeating: 0, count: bd)
                btmp = [Float](repeating: 0, count: bd)
            }
            let bffCount = batch * ffDim
            if bff.count < bffCount {
                bff = [Float](repeating: 0, count: bffCount)
            }
        }
    }

    private var encSc = [Float](repeating: 0, count: 64)
    private var encX: [Float] = []
    private var encY: [Float] = []
    private var encQ: [Float] = []
    private var encK: [Float] = []
    private var encV: [Float] = []
    private var encA: [Float] = []
    private var encTmp: [Float] = []
    private var encFf: [Float]
    private var encStripScratch: [Float]

    init(weights w: TlmWeights, d: Int, heads: Int, nEnc: Int, nDec: Int, nTgt: Int) throws {
        self.d = d
        self.heads = heads
        self.nEnc = nEnc
        self.nDec = nDec
        self.nTgt = nTgt
        self.se = try w.f("se.weight")
        self.sp = try w.f("sp.weight")
        self.te = try w.f("te.weight")
        self.tp = try w.f("tp.weight")
        self.ne = try w.norm("ne")
        self.nd = try w.norm("nd")
        self.outL = try w.lin("out")
        var encList: [EncL] = []
        for l in 0..<nEnc {
            let p = "enc.\(l)"
            encList.append(try EncL(
                n1: w.norm("\(p).n1"), q: w.lin("\(p).att.q"), k: w.lin("\(p).att.k"),
                v: w.lin("\(p).att.v"), o: w.lin("\(p).att.o"),
                n2: w.norm("\(p).n2"), fa: w.lin("\(p).ff.a"), fb: w.lin("\(p).ff.b")
            ))
        }
        self.enc = encList
        var decList: [DecL] = []
        for l in 0..<nDec {
            let p = "dec.\(l)"
            decList.append(try DecL(
                n1: w.norm("\(p).n1"), sq: w.lin("\(p).sa.q"), sk: w.lin("\(p).sa.k"),
                sv: w.lin("\(p).sa.v"), so: w.lin("\(p).sa.o"),
                n2: w.norm("\(p).n2"), cq: w.lin("\(p).ca.q"), ck: w.lin("\(p).ca.k"),
                cv: w.lin("\(p).ca.v"), co: w.lin("\(p).ca.o"),
                n3: w.norm("\(p).n3"), fa: w.lin("\(p).ff.a"), fb: w.lin("\(p).ff.b")
            ))
        }
        self.dec = decList
        self.maxPos = tp.count / d
        self.ffDim = encList[0].fa.nOut
        self.sqrtD = sqrtf(Float(d))
        self.encFf = [Float](repeating: 0, count: ffDim)
        self.encStripScratch = [Float](repeating: 0, count: TlmLin.tileRows * max(d, ffDim))
    }

    func newDec() -> Dec { Dec(layers: nDec, positions: maxPos, d: d) }
    func newScr() -> Scr { Scr(d: d, ffDim: ffDim, nDec: nDec, maxPos: maxPos, nTgt: nTgt) }

    func encode(_ src: [Int], stale: (() -> Bool)?) throws -> Enc {
        let s = src.count
        let sd = s * d
        if encX.count < sd {
            encX = [Float](repeating: 0, count: sd)
            encY = [Float](repeating: 0, count: sd)
            encQ = [Float](repeating: 0, count: sd)
            encK = [Float](repeating: 0, count: sd)
            encV = [Float](repeating: 0, count: sd)
            encA = [Float](repeating: 0, count: sd)
            encTmp = [Float](repeating: 0, count: sd)
        }
        let sff = s * ffDim
        if encFf.count < sff {
            encFf = [Float](repeating: 0, count: sff)
        }
        if encSc.count < s {
            encSc = [Float](repeating: 0, count: s)
        }

        for i in 0..<s {
            let srcBase = src[i] * d
            let posBase = i * d
            for j in 0..<d {
                encX[posBase + j] = se[srcBase + j] * sqrtD + sp[posBase + j]
            }
        }
        for l in enc {
            if stale?() == true { throw TlmStaleError() }
            for i in 0..<s {
                let off = i * d
                l.n1.apply(encX, off, &encY, off)
            }
            l.q.mm(encY, 0, batch: s, &encQ, 0, stripScratch: &encStripScratch)
            l.k.mm(encY, 0, batch: s, &encK, 0, stripScratch: &encStripScratch)
            l.v.mm(encY, 0, batch: s, &encV, 0, stripScratch: &encStripScratch)
            for i in 0..<s {
                let off = i * d
                TlmNn.attend(q: encQ, qo: off, k: encK, v: encV, n: s, out: &encA, oo: off, heads: heads, d: d, sc: &encSc)
            }
            l.o.mm(encA, 0, batch: s, &encTmp, 0, stripScratch: &encStripScratch)
            for i in 0..<sd { encX[i] += encTmp[i] }

            for i in 0..<s {
                let off = i * d
                l.n2.apply(encX, off, &encY, off)
            }
            l.fa.mm(encY, 0, batch: s, &encFf, 0, stripScratch: &encStripScratch)
            TlmNn.geluInPlace(&encFf, sff)
            l.fb.mm(encFf, 0, batch: s, &encTmp, 0, stripScratch: &encStripScratch)
            for i in 0..<sd { encX[i] += encTmp[i] }
        }
        for i in 0..<s {
            ne.apply(encX, i * d, &encY, i * d)
        }
        var ck = (0..<nDec).map { _ in [Float](repeating: 0, count: sd) }
        var cv = (0..<nDec).map { _ in [Float](repeating: 0, count: sd) }
        for l in 0..<nDec {
            dec[l].ck.mm(encY, 0, batch: s, &ck[l], 0, stripScratch: &encStripScratch)
            dec[l].cv.mm(encY, 0, batch: s, &cv[l], 0, stripScratch: &encStripScratch)
        }
        return Enc(ids: src, crossK: ck, crossV: cv)
    }

    func step(_ e: Enc, _ st: Dec, token: Int, pos: Int, _ r: Scr, out: inout [Float]) {
        let tokBase = token * d
        let posBase = pos * d
        for j in 0..<d {
            r.x[j] = te[tokBase + j] * sqrtD + tp[posBase + j]
        }
        let s = e.ids.count
        for li in 0..<nDec {
            let l = dec[li]
            l.n1.apply(r.x, 0, &r.y, 0)
            l.sq.mv(r.y, 0, &r.q, 0, rowScratch: &r.rowScratch)
            l.sk.mv(r.y, 0, &st.k[li], posBase, rowScratch: &r.rowScratch)
            l.sv.mv(r.y, 0, &st.v[li], posBase, rowScratch: &r.rowScratch)
            TlmNn.attend(q: r.q, qo: 0, k: st.k[li], v: st.v[li], n: pos + 1, out: &r.a, oo: 0, heads: heads, d: d, sc: &r.sc)
            l.so.mv(r.a, 0, &r.tmp, 0, rowScratch: &r.rowScratch)
            for j in 0..<d { r.x[j] += r.tmp[j] }

            l.n2.apply(r.x, 0, &r.y, 0)
            l.cq.mv(r.y, 0, &r.q, 0, rowScratch: &r.rowScratch)
            TlmNn.attend(q: r.q, qo: 0, k: e.crossK[li], v: e.crossV[li], n: s, out: &r.a, oo: 0, heads: heads, d: d, sc: &r.sc)
            l.co.mv(r.a, 0, &r.tmp, 0, rowScratch: &r.rowScratch)
            for j in 0..<d { r.x[j] += r.tmp[j] }

            l.n3.apply(r.x, 0, &r.y, 0)
            l.fa.mv(r.y, 0, &r.ff, 0, rowScratch: &r.rowScratch)
            TlmNn.geluInPlace(&r.ff, ffDim)
            l.fb.mv(r.ff, 0, &r.tmp, 0, rowScratch: &r.rowScratch)
            for j in 0..<d { r.x[j] += r.tmp[j] }
        }
        nd.apply(r.x, 0, &r.y, 0)
        outL.mv(r.y, 0, &out, 0, rowScratch: &r.rowScratch)
        var mx = out[0]
        for i in 1..<nTgt {
            if out[i] > mx { mx = out[i] }
        }
        var z: Float = 0
        for i in 0..<nTgt {
            z += expf(out[i] - mx)
        }
        let lz = mx + logf(z)
        for i in 0..<nTgt {
            out[i] -= lz
        }
    }

    /// Batched decoder step across `activeCount` active beams (`B <= k`).
    /// Runs all 24 int8 decoder projections and `outL` via `TlmLin.mm` while preserving per-beam KV cache
    /// attention and per-beam log-softmax outputs packed at `out[bi * nTgt ..< (bi + 1) * nTgt]`.
    func stepBatch(
        _ e: Enc,
        states: [Dec],
        activeIndices: [Int],
        tokens: [Int],
        activeCount: Int,
        pos: Int,
        _ r: Scr,
        out: inout [Float],
        stale: (() -> Bool)? = nil
    ) throws {
        guard activeCount > 0 else { return }
        let B = activeCount
        let bd = B * d
        let bffCount = B * ffDim
        r.ensureBatchCapacity(B, d: d, ffDim: ffDim)

        let posBase = pos * d
        for bi in 0..<B {
            let tokBase = tokens[bi] * d
            let off = bi * d
            for j in 0..<d {
                r.bx[off + j] = te[tokBase + j] * sqrtD + tp[posBase + j]
            }
        }
        let s = e.ids.count
        let dBytes = d * MemoryLayout<Float>.size
        for li in 0..<nDec {
            if stale?() == true { throw TlmStaleError() }
            let l = dec[li]
            for bi in 0..<B {
                let off = bi * d
                l.n1.apply(r.bx, off, &r.by, off)
            }
            l.sq.mm(r.by, 0, batch: B, &r.bq, 0, stripScratch: &encStripScratch)
            l.sk.mm(r.by, 0, batch: B, &r.bk, 0, stripScratch: &encStripScratch)
            l.sv.mm(r.by, 0, batch: B, &r.bv, 0, stripScratch: &encStripScratch)
            for bi in 0..<B {
                let st = states[activeIndices[bi]]
                let off = bi * d
                st.k[li].withUnsafeMutableBufferPointer { dst in
                    r.bk.withUnsafeBufferPointer { src in
                        if let dp = dst.baseAddress?.advanced(by: posBase),
                           let sp = src.baseAddress?.advanced(by: off) {
                            memcpy(dp, sp, dBytes)
                        }
                    }
                }
                st.v[li].withUnsafeMutableBufferPointer { dst in
                    r.bv.withUnsafeBufferPointer { src in
                        if let dp = dst.baseAddress?.advanced(by: posBase),
                           let sp = src.baseAddress?.advanced(by: off) {
                            memcpy(dp, sp, dBytes)
                        }
                    }
                }
                TlmNn.attend(q: r.bq, qo: off, k: st.k[li], v: st.v[li], n: pos + 1, out: &r.ba, oo: off, heads: heads, d: d, sc: &r.sc)
            }
            l.so.mm(r.ba, 0, batch: B, &r.btmp, 0, stripScratch: &encStripScratch)
            for i in 0..<bd { r.bx[i] += r.btmp[i] }

            for bi in 0..<B {
                let off = bi * d
                l.n2.apply(r.bx, off, &r.by, off)
            }
            l.cq.mm(r.by, 0, batch: B, &r.bq, 0, stripScratch: &encStripScratch)
            for bi in 0..<B {
                let off = bi * d
                TlmNn.attend(q: r.bq, qo: off, k: e.crossK[li], v: e.crossV[li], n: s, out: &r.ba, oo: off, heads: heads, d: d, sc: &r.sc)
            }
            l.co.mm(r.ba, 0, batch: B, &r.btmp, 0, stripScratch: &encStripScratch)
            for i in 0..<bd { r.bx[i] += r.btmp[i] }

            for bi in 0..<B {
                let off = bi * d
                l.n3.apply(r.bx, off, &r.by, off)
            }
            l.fa.mm(r.by, 0, batch: B, &r.bff, 0, stripScratch: &encStripScratch)
            TlmNn.geluInPlace(&r.bff, bffCount)
            l.fb.mm(r.bff, 0, batch: B, &r.btmp, 0, stripScratch: &encStripScratch)
            for i in 0..<bd { r.bx[i] += r.btmp[i] }
        }

        for bi in 0..<B {
            let off = bi * d
            nd.apply(r.bx, off, &r.by, off)
        }
        outL.mm(r.by, 0, batch: B, &out, 0, stripScratch: &encStripScratch)
        for bi in 0..<B {
            let outOff = bi * nTgt
            var mx = out[outOff]
            for i in 1..<nTgt {
                let v = out[outOff + i]
                if v > mx { mx = v }
            }
            var z: Float = 0
            for i in 0..<nTgt {
                z += expf(out[outOff + i] - mx)
            }
            let lz = mx + logf(z)
            for i in 0..<nTgt {
                out[outOff + i] -= lz
            }
        }
    }

    /// Causal batched decoder step for `count` consecutive positions `[startPos ..< startPos + count]`.
    /// Runs all int8 decoder projections and `outL` via `TlmLin.mm` in a single weight pass, writing
    /// self-attention K/V directly into `st.k[li]` / `st.v[li]` at `startPos * d` and log-probabilities
    /// into `out[outOffset ..< outOffset + count * nTgt]`.
    func stepCausalBatch(
        _ e: Enc,
        _ st: Dec,
        tokens: [Int],
        tokenOffset: Int,
        startPos: Int,
        count: Int,
        _ r: Scr,
        out: inout [Float],
        outOffset: Int,
        stale: (() -> Bool)? = nil
    ) throws {
        guard count > 0 else { return }
        let L = count
        let ld = L * d
        let lff = L * ffDim
        r.ensureBatchCapacity(L, d: d, ffDim: ffDim)

        let s = e.ids.count
        let neededSc = max(s, startPos + L)
        if r.sc.count < neededSc {
            r.sc = [Float](repeating: 0, count: neededSc)
        }

        for p in 0..<L {
            let tokBase = tokens[tokenOffset + p] * d
            let posBase = (startPos + p) * d
            let off = p * d
            for j in 0..<d {
                r.bx[off + j] = te[tokBase + j] * sqrtD + tp[posBase + j]
            }
        }

        let kvOffset = startPos * d
        for li in 0..<nDec {
            if stale?() == true { throw TlmStaleError() }
            let l = dec[li]
            for p in 0..<L {
                let off = p * d
                l.n1.apply(r.bx, off, &r.by, off)
            }
            l.sq.mm(r.by, 0, batch: L, &r.bq, 0, stripScratch: &encStripScratch)
            l.sk.mm(r.by, 0, batch: L, &st.k[li], kvOffset, stripScratch: &encStripScratch)
            l.sv.mm(r.by, 0, batch: L, &st.v[li], kvOffset, stripScratch: &encStripScratch)
            for p in 0..<L {
                let off = p * d
                TlmNn.attend(
                    q: r.bq, qo: off,
                    k: st.k[li], v: st.v[li],
                    n: startPos + p + 1,
                    out: &r.ba, oo: off,
                    heads: heads, d: d,
                    sc: &r.sc
                )
            }
            l.so.mm(r.ba, 0, batch: L, &r.btmp, 0, stripScratch: &encStripScratch)
            for i in 0..<ld { r.bx[i] += r.btmp[i] }

            for p in 0..<L {
                let off = p * d
                l.n2.apply(r.bx, off, &r.by, off)
            }
            l.cq.mm(r.by, 0, batch: L, &r.bq, 0, stripScratch: &encStripScratch)
            for p in 0..<L {
                let off = p * d
                TlmNn.attend(
                    q: r.bq, qo: off,
                    k: e.crossK[li], v: e.crossV[li],
                    n: s,
                    out: &r.ba, oo: off,
                    heads: heads, d: d,
                    sc: &r.sc
                )
            }
            l.co.mm(r.ba, 0, batch: L, &r.btmp, 0, stripScratch: &encStripScratch)
            for i in 0..<ld { r.bx[i] += r.btmp[i] }

            for p in 0..<L {
                let off = p * d
                l.n3.apply(r.bx, off, &r.by, off)
            }
            l.fa.mm(r.by, 0, batch: L, &r.bff, 0, stripScratch: &encStripScratch)
            TlmNn.geluInPlace(&r.bff, lff)
            l.fb.mm(r.bff, 0, batch: L, &r.btmp, 0, stripScratch: &encStripScratch)
            for i in 0..<ld { r.bx[i] += r.btmp[i] }
        }

        if stale?() == true { throw TlmStaleError() }
        for p in 0..<L {
            let off = p * d
            nd.apply(r.bx, off, &r.by, off)
        }
        outL.mm(r.by, 0, batch: L, &out, outOffset, stripScratch: &encStripScratch)
        for p in 0..<L {
            let outOff = outOffset + p * nTgt
            var mx = out[outOff]
            for i in 1..<nTgt {
                let v = out[outOff + i]
                if v > mx { mx = v }
            }
            var z: Float = 0
            for i in 0..<nTgt {
                z += expf(out[outOff + i] - mx)
            }
            let lz = mx + logf(z)
            for i in 0..<nTgt {
                out[outOff + i] -= lz
            }
        }
    }
}

/// Pure-Swift Stage-1 seq2seq neural backend (port of `KtNeural`).
public final class SwiftNeural: TlmNeuralProtocol, @unchecked Sendable {
    private let net: TlmSeq2Seq
    private let s2i: [String: Int]
    private let tgt: [String]
    private let t2iScalar: [UnicodeScalar: Int]
    private let maxSrc: Int
    public let lower: Bool
    public var stale: (() -> Bool)?

    private let scr: TlmSeq2Seq.Scr
    private var beamStatesA: [TlmSeq2Seq.Dec]?
    private var beamStatesB: [TlmSeq2Seq.Dec]?

    public init(
        data: Data,
        vocabSrc: [String],
        vocabTgt: [String],
        maxSrc: Int,
        d: Int,
        heads: Int,
        nEnc: Int,
        nDec: Int,
        lower: Bool = false
    ) throws {
        let weights = try TlmWeights(data: data)
        self.net = try TlmSeq2Seq(weights: weights, d: d, heads: heads, nEnc: nEnc, nDec: nDec, nTgt: vocabTgt.count)
        self.tgt = vocabTgt
        self.maxSrc = maxSrc
        self.lower = lower
        var sMap: [String: Int] = [:]
        for (i, tok) in vocabSrc.enumerated() { sMap[tok] = i }
        self.s2i = sMap
        var tMap: [UnicodeScalar: Int] = [:]
        for (i, tok) in vocabTgt.enumerated() {
            if tok.unicodeScalars.count == 1, let sc = tok.unicodeScalars.first {
                tMap[sc] = i
            }
        }
        self.t2iScalar = tMap
        self.scr = net.newScr()
    }

    public func encode(word: String, lang: String) throws -> Any {
        var ids: [Int] = []
        ids.reserveCapacity(min(maxSrc, word.scalarCount + 1))
        if let langId = s2i["<\(lang)>"] {
            ids.append(langId)
        }
        let w = lower ? word.lowercased() : word
        for sc in w.unicodeScalars {
            if let id = s2i[String(sc)] {
                ids.append(id)
                if ids.count == maxSrc { break }
            }
        }
        return try net.encode(ids, stale: stale)
    }

    public func score(enc: Any, cands: [String]) throws -> [Float] {
        let e = enc as! TlmSeq2Seq.Enc
        let n = cands.count
        var out = [Float](repeating: -1e9, count: n)
        var seqs = [[Int]?](repeating: nil, count: n)
        var ok = 0
        for ci in 0..<n {
            let c = cands[ci]
            let scalars = c.unicodeScalars
            if scalars.count > 32 { continue }
            var a = [Int](repeating: 0, count: scalars.count + 2)
            a[0] = 1
            var good = true
            var j = 0
            for sc in scalars {
                guard let id = t2iScalar[sc] else {
                    good = false
                    break
                }
                a[j + 1] = id
                j += 1
            }
            if !good { continue }
            a[a.count - 1] = 2
            seqs[ci] = a
            ok += 1
        }
        if ok == 0 { return out }

        var order: [Int] = []
        order.reserveCapacity(ok)
        for ci in 0..<n where seqs[ci] != nil {
            order.append(ci)
        }
        order.sort { a, b in
            let x = seqs[a]!
            let y = seqs[b]!
            var i = 0
            while i < x.count && i < y.count && x[i] == y[i] { i += 1 }
            if i < x.count && i < y.count { return x[i] < y[i] }
            return x.count < y.count
        }

        let r = scr
        let nTgt = net.nTgt
        r.consumedLen = 0
        for ci in order {
            if stale?() == true { throw TlmStaleError() }
            let t = seqs[ci]!
            let steps = t.count - 1
            var common = 0
            let cl = r.consumedLen
            while common < cl && common < steps && r.consumed[common] == t[common] {
                common += 1
            }
            let rem = steps - common
            if rem > 0 {
                try net.stepCausalBatch(
                    e, r.dec,
                    tokens: t, tokenOffset: common,
                    startPos: common, count: rem,
                    r,
                    out: &r.lp, outOffset: common * nTgt,
                    stale: stale
                )
                for j in common..<steps {
                    r.consumed[j] = t[j]
                }
            }
            r.consumedLen = steps
            var s: Float = 0
            for j in 0..<steps {
                s += r.lp[j * nTgt + t[j + 1]]
            }
            out[ci] = s
        }
        return out
    }

    public func beam(enc: Any, k: Int) throws -> [(String, Float)] {
        let e = enc as! TlmSeq2Seq.Enc
        let V = tgt.count
        let r = scr
        var states: [TlmSeq2Seq.Dec]
        if let existing = beamStatesA, existing.count == k {
            states = existing
        } else {
            states = (0..<k).map { _ in net.newDec() }
            beamStatesA = states
        }
        var next: [TlmSeq2Seq.Dec]
        if let existing = beamStatesB, existing.count == k {
            next = existing
        } else {
            next = (0..<k).map { _ in net.newDec() }
            beamStatesB = next
        }

        let maxLen = 36
        var ys = (0..<k).map { _ -> [Int] in
            var a = [Int](repeating: 0, count: maxLen)
            a[0] = 1
            return a
        }
        var ysNext = (0..<k).map { _ in [Int](repeating: 0, count: maxLen) }
        var sc = (0..<k).map { $0 == 0 ? Float(0) : Float(-1e9) }
        var fin = [Bool](repeating: false, count: k)
        let capacity = k * V
        var cScore = [Float](repeating: 0, count: capacity)
        var cB = [Int](repeating: 0, count: capacity)
        var cV = [Int](repeating: 0, count: capacity)
        var picked = [Bool](repeating: false, count: capacity)
        var lpBatch = [Float](repeating: 0, count: k * V)
        var activeBeams = [Int](repeating: 0, count: k)
        var activeTokens = [Int](repeating: 0, count: k)
        var topB = [Int](repeating: 0, count: k)
        var topV = [Int](repeating: 0, count: k)
        var topS = [Float](repeating: 0, count: k)
        var len = 1

        for _ in 0..<34 {
            if stale?() == true { throw TlmStaleError() }
            let l = len
            var m = 0
            var activeCount = 0
            for b in 0..<k {
                if fin[b] {
                    cScore[m] = sc[b]
                    cB[m] = b
                    cV[m] = 0
                    m += 1
                    continue
                }
                if sc[b] < -5e8 { continue }
                activeBeams[activeCount] = b
                activeTokens[activeCount] = ys[b][l - 1]
                activeCount += 1
            }
            if activeCount > 0 {
                if stale?() == true { throw TlmStaleError() }
                try net.stepBatch(
                    e,
                    states: states,
                    activeIndices: activeBeams,
                    tokens: activeTokens,
                    activeCount: activeCount,
                    pos: l - 1,
                    r,
                    out: &lpBatch,
                    stale: stale
                )
                for bi in 0..<activeCount {
                    let b = activeBeams[bi]
                    let base = sc[b]
                    let lpOff = bi * V
                    for v in 2..<V {
                        cScore[m] = base + lpBatch[lpOff + v]
                        cB[m] = b
                        cV[m] = v
                        m += 1
                    }
                }
            }
            if m == 0 { break }
            for i in 0..<m { picked[i] = false }
            let n = min(k, m)
            for t in 0..<n {
                var best = -1
                for i in 0..<m {
                    if picked[i] { continue }
                    if best < 0 || cScore[i] > cScore[best] ||
                        (cScore[i] == cScore[best] && cB[i] * V + cV[i] < cB[best] * V + cV[best]) {
                        best = i
                    }
                }
                picked[best] = true
                topB[t] = cB[best]
                topV[t] = cV[best]
                topS[t] = cScore[best]
            }
            var newFin = [Bool](repeating: false, count: k)
            var newSc = [Float](repeating: 0, count: k)
            for i in 0..<k {
                if i < n {
                    next[i].copyFrom(states[topB[i]], upTo: l, d: net.d)
                    for j in 0..<l { ysNext[i][j] = ys[topB[i]][j] }
                    ysNext[i][l] = topV[i]
                    newFin[i] = fin[topB[i]] || topV[i] == 2
                    newSc[i] = topS[i]
                } else {
                    for j in 0..<l { ysNext[i][j] = ys[0][j] }
                    ysNext[i][l] = 0
                    newFin[i] = true
                    newSc[i] = -1e9
                }
            }
            swap(&states, &next)
            swap(&ys, &ysNext)
            fin = newFin
            sc = newSc
            len = l + 1
            var all = true
            for i in 0..<k where !fin[i] {
                all = false
                break
            }
            if all { break }
        }

        var out = OrderedMap<String, Float>()
        for b in 0..<k {
            var s = ""
            for i in 1..<len {
                let t = ys[b][i]
                if t == 0 || t == 2 { break }
                s.append(tgt[t])
            }
            if !s.isEmpty && !out.contains(s) && sc[b] > -1e8 {
                out[s] = sc[b]
            }
        }
        return Array(out)
    }
}

/// Stage 2: 3-layer bidirectional context scorer over an 11-word window (port of `KtCtx`).
public final class SwiftCtx: TlmCtxScorerProtocol, @unchecked Sendable {
    public let vocab: [String: Int]
    private let w: TlmWeights
    private let emb: TlmTensor
    private let d: Int
    private let pos: [Float]
    private let cbias: [Float]
    private let heads: Int
    private let nL: Int

    private struct Blk {
        let ln1: TlmLNorm, qkv: TlmLin, o: TlmLin, ln2: TlmLNorm, f1: TlmLin, f2: TlmLin
    }
    private let blocks: [Blk]
    private let lnF: TlmLNorm
    private let proj: TlmLin
    private let W: Int
    private let centre: Int

    // Scratch buffers
    private var x: [Float]
    private var y: [Float]
    private var qkv: [Float]
    private var k: [Float]
    private var v: [Float]
    private var a: [Float]
    private var tmp: [Float]
    private var sc: [Float]
    private var ff: [Float]
    private var rowScratch: [Float]
    private var stripScratch: [Float]
    private var aBatch: [Float]
    private var tmpBatch: [Float]
    private var ffBatch: [Float]
    private var activePos: [Int]
    private var skip: [Bool]
    private var hn: [Float]
    private var h: [Float]
    private var e: [Float]
    private let ffDim: Int

    private let hCache = LRUCache<[Int], [Float]>(capacity: 96)

    public init(data: Data, words: [String], heads: Int = 4) throws {
        var vMap: [String: Int] = [:]
        vMap.reserveCapacity(words.count)
        for (i, w) in words.enumerated() { vMap[w] = i }
        self.vocab = vMap
        self.heads = heads
        let weights = try TlmWeights(data: data)
        self.w = weights
        self.emb = try weights.get("emb")
        self.d = emb.dims[1]
        self.pos = try weights.f("pos")
        self.cbias = try weights.f("cbias")
        var layers = 0
        for i in 0..<16 {
            if weights.has("blocks.\(i).qkv.weight") { layers += 1 }
        }
        self.nL = layers
        var blks: [Blk] = []
        for i in 0..<layers {
            blks.append(try Blk(
                ln1: weights.norm("blocks.\(i).ln1"),
                qkv: weights.lin("blocks.\(i).qkv"),
                o: weights.lin("blocks.\(i).o"),
                ln2: weights.norm("blocks.\(i).ln2"),
                f1: weights.lin("blocks.\(i).f1"),
                f2: weights.lin("blocks.\(i).f2")
            ))
        }
        self.blocks = blks
        self.lnF = try weights.norm("ln")
        self.proj = try weights.lin("proj")
        self.W = pos.count / d
        self.centre = W / 2

        let ffDim = blks[0].f1.nOut
        self.ffDim = ffDim
        self.x = [Float](repeating: 0, count: W * d)
        self.y = [Float](repeating: 0, count: W * d)
        self.qkv = [Float](repeating: 0, count: W * 3 * d)
        self.k = [Float](repeating: 0, count: W * d)
        self.v = [Float](repeating: 0, count: W * d)
        self.a = [Float](repeating: 0, count: d)
        self.tmp = [Float](repeating: 0, count: d)
        self.sc = [Float](repeating: 0, count: W + 1)
        self.ff = [Float](repeating: 0, count: ffDim)
        self.rowScratch = [Float](repeating: 0, count: max(3 * d, ffDim))
        self.stripScratch = [Float](repeating: 0, count: TlmLin.tileRows * max(3 * d, ffDim))
        self.aBatch = [Float](repeating: 0, count: W * d)
        self.tmpBatch = [Float](repeating: 0, count: W * d)
        self.ffBatch = [Float](repeating: 0, count: W * ffDim)
        self.activePos = [Int](repeating: 0, count: W)
        self.skip = [Bool](repeating: false, count: W)
        self.hn = [Float](repeating: 0, count: d)
        self.h = [Float](repeating: 0, count: d)
        self.e = [Float](repeating: 0, count: d)
    }

    private func row(_ id: Int, into out: inout [Float], off: Int) {
        let s = emb.rowScale![id]
        let baseOff = emb.qOffset + id * d
        w.data.withUnsafeBytes { raw in
            guard let qPtr = raw.baseAddress?.assumingMemoryBound(to: Int8.self).advanced(by: baseOff) else { return }
            #if canImport(Accelerate)
            out.withUnsafeMutableBufferPointer { oBuf in
                guard let oPtr = oBuf.baseAddress?.advanced(by: off) else { return }
                vDSP_vflt8(qPtr, 1, oPtr, 1, vDSP_Length(d))
                var sv = s
                vDSP_vsmul(oPtr, 1, &sv, oPtr, 1, vDSP_Length(d))
            }
            #else
            for j in 0..<d {
                out[off + j] = Float(qPtr[j]) * s
            }
            #endif
        }
    }

    public func score(win: [Int], cand: [Int]) -> [Float] {
        let hv: [Float]
        if let cached = hCache.get(win) {
            hv = cached
        } else {
            encodeWindow(win)
            hv = h
            hCache.set(win, value: hv)
        }
        var out = [Float](repeating: 0, count: cand.count)
        for ci in 0..<cand.count {
            row(cand[ci], into: &e, off: 0)
            out[ci] = cbias[cand[ci]] + TlmNn.dot(hv, 0, e, 0, d)
        }
        return out
    }

    func encodeWindow(_ win: [Int]) {
        let n = W
        var activeCount = 0
        var centreAi = -1
        for i in 0..<n {
            let isSkip = win[i] == 0
            skip[i] = isSkip
            if !isSkip {
                if i == centre { centreAi = activeCount }
                activePos[activeCount] = i
                activeCount += 1
            }
        }
        for ai in 0..<activeCount {
            let i = activePos[ai]
            let base = i * d
            row(win[i], into: &x, off: base)
            for j in 0..<d { x[base + j] += pos[base + j] }
        }
        if activeCount > 0 {
            for (bi, b) in blocks.enumerated() {
                let last = bi == nL - 1
                for ai in 0..<activeCount {
                    let i = activePos[ai]
                    b.ln1.apply(x, i * d, &y, ai * d)
                }
                b.qkv.mm(y, 0, batch: activeCount, &qkv, 0, stripScratch: &stripScratch)
                for ai in 0..<activeCount {
                    let i = activePos[ai]
                    let off = i * d
                    let qkvOff = ai * 3 * d
                    for j in 0..<d {
                        k[off + j] = qkv[qkvOff + d + j]
                        v[off + j] = qkv[qkvOff + 2 * d + j]
                    }
                }
                if last {
                    if centreAi >= 0 {
                        let off = centre * d
                        TlmNn.attend(q: qkv, qo: centreAi * 3 * d, k: k, v: v, n: n, out: &a, oo: 0, heads: heads, d: d, sc: &sc, skip: skip)
                        b.o.mv(a, 0, &tmp, 0, rowScratch: &rowScratch)
                        for j in 0..<d { x[off + j] += tmp[j] }
                        b.ln2.apply(x, off, &y, 0)
                        b.f1.mv(y, 0, &ff, 0, rowScratch: &rowScratch)
                        TlmNn.geluInPlace(&ff, ffDim)
                        b.f2.mv(ff, 0, &tmp, 0, rowScratch: &rowScratch)
                        for j in 0..<d { x[off + j] += tmp[j] }
                    }
                } else {
                    for ai in 0..<activeCount {
                        TlmNn.attend(q: qkv, qo: ai * 3 * d, k: k, v: v, n: n, out: &aBatch, oo: ai * d, heads: heads, d: d, sc: &sc, skip: skip)
                    }
                    b.o.mm(aBatch, 0, batch: activeCount, &tmpBatch, 0, stripScratch: &stripScratch)
                    for ai in 0..<activeCount {
                        let off = activePos[ai] * d
                        let bOff = ai * d
                        for j in 0..<d { x[off + j] += tmpBatch[bOff + j] }
                        b.ln2.apply(x, off, &y, bOff)
                    }
                    b.f1.mm(y, 0, batch: activeCount, &ffBatch, 0, stripScratch: &stripScratch)
                    TlmNn.geluInPlace(&ffBatch, activeCount * ffDim)
                    b.f2.mm(ffBatch, 0, batch: activeCount, &tmpBatch, 0, stripScratch: &stripScratch)
                    for ai in 0..<activeCount {
                        let off = activePos[ai] * d
                        let bOff = ai * d
                        for j in 0..<d { x[off + j] += tmpBatch[bOff + j] }
                    }
                }
            }
        }
        lnF.apply(x, centre * d, &hn, 0)
        proj.mv(hn, 0, &h, 0, rowScratch: &rowScratch)
    }
}
