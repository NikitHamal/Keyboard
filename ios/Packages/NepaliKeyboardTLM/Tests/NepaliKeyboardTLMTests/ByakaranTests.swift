import Foundation
import XCTest
@testable import NepaliKeyboardTLM

final class ByakaranTests: XCTestCase {
    func testQuantizationAndMatvecParity() {
        let samples: [Float] = [0, 1, -1, 0.5, -0.25, 3.5, -12.75]
        for v in samples {
            let back = Byk4Quant.f16ToF32(Byk4Quant.f32ToF16(v))
            XCTAssertLessThanOrEqual(abs(back - v), max(1e-3, abs(v) * 1e-2))
        }

        let rows = 4
        let cols = 256
        let x: [Float] = (0..<cols).map { Float(($0 % 13) - 6) * 0.17 }
        let w: [Float] = (0..<(rows * cols)).map { Float((($0 * 7) % 19) - 9) * 0.09 }

        let wF16 = Byk4Quant.quantizeFp16(w)
        var outF16 = [Float](repeating: 0, count: rows)
        Byk4Quant.matvec(data: wF16, wBaseOffset: 0, dtype: .fp16, rows: rows, cols: cols, x: x, out: &outF16)

        let wQ8 = Byk4Quant.quantizeQ8_0(w)
        var outQ8 = [Float](repeating: 0, count: rows)
        Byk4Quant.matvec(data: wQ8, wBaseOffset: 0, dtype: .q8_0, rows: rows, cols: cols, x: x, out: &outQ8)

        let wQ4 = Byk4Quant.quantizeQ4B128(w)
        var outQ4 = [Float](repeating: 0, count: rows)
        Byk4Quant.matvec(data: wQ4, wBaseOffset: 0, dtype: .q4B128, rows: rows, cols: cols, x: x, out: &outQ4)

        for r in 0..<rows {
            var expected: Float = 0
            for c in 0..<cols { expected += w[r * cols + c] * x[c] }
            XCTAssertLessThan(abs(outF16[r] - expected), 0.05)
            XCTAssertLessThan(abs(outQ8[r] - expected), 0.15)
            XCTAssertLessThan(abs(outQ4[r] - expected), 1.2)
        }
    }

    func testByk4FormatRoundtripAndMalformedRejection() throws {
        let cfg = ByakaranConfig(
            vocabSize: 16, d: 16, nEnc: 1, nDec: 1,
            nHeads: 2, nKvHeads: 2, ff: 32, maxLen: 32,
            padId: 0, bosId: 2, eosId: 3
        )
        let builder = Byk4Builder(config: cfg)
        builder.addTensor(name: "t1", shape: [4], dtype: .fp16, data: Byk4Quant.quantizeFp16([1, 2, 3, 4]))
        let raw = try builder.finish()

        let parsed = try Byk4File.fromData(raw)
        XCTAssertEqual(parsed.header.config.vocabSize, 16)
        let meta = try parsed.requireTensorMeta("t1")
        XCTAssertEqual(parsed.tensorBaseOffset(meta) % Byk4File.alignment, 0)

        var badMagic = raw
        badMagic[0] = 0x58
        XCTAssertThrowsError(try Byk4File.fromData(badMagic))

        var badVersion = raw
        badVersion[4] = 9
        XCTAssertThrowsError(try Byk4File.fromData(badVersion))
    }

    func testGatePresetsAndSyntheticModelForwardPass() throws {
        XCTAssertEqual(ByakaranModel.defaultV01GatePresets.count, 5)
        XCTAssertEqual(ByakaranModel.defaultV01GatePresets["balanced"]?.sentThreshold, 0.35)
        XCTAssertEqual(ByakaranModel.defaultV01GatePresets["high_prec_90"]?.sentThreshold, 0.8)
        XCTAssertEqual(ByakaranModel.defaultV01GatePresets["strict_95"]?.mode, .weighted)
        XCTAssertEqual(ByakaranModel.defaultV01GatePresets["ultra_safe_97"]?.sentThreshold, 0.98)
        XCTAssertEqual(ByakaranModel.defaultV01GatePresets["max_safe_98"]?.mode, .weighted)

        let modelData = try buildSyntheticModelData()
        let model = try ByakaranModel.fromData(modelData)
        let alwaysDecode = ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 0.0)
        let res = model.correctIds([2, 4, 5, 3], opts: ByakaranCorrectionOptions(gateOverride: alwaysDecode, maxPasses: 2, maxNewTokens: 8))
        XCTAssertFalse(res.earlyExit)
        XCTAssertEqual(res.tokErrProbs.count, 2)
        XCTAssertGreaterThanOrEqual(res.passes, 1)

        // BOS/EOS-only input still pools non-pad tokens for sentProb, while tokErrProbs and maxTokProb stay content-only
        let bosEosOnly = model.correctIds([2, 3], opts: ByakaranCorrectionOptions(gateOverride: ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 1.1)))
        XCTAssertTrue(bosEosOnly.earlyExit)
        XCTAssertEqual(bosEosOnly.tokErrProbs.count, 0)
        XCTAssertEqual(bosEosOnly.maxTokProb, 0)
        XCTAssertGreaterThan(bosEosOnly.sentProb, 0)

        // Empty input early-exits cleanly
        let emptyRes = model.correctIds([], opts: ByakaranCorrectionOptions(gateOverride: alwaysDecode, maxPasses: 2))
        XCTAssertTrue(emptyRes.earlyExit)
        XCTAssertTrue(emptyRes.outIds.isEmpty)
        XCTAssertEqual(emptyRes.passes, 1)
    }

    func testCorrectTextEarlyExitAppliesGuardAndReturnsUnchangedDiffReport() throws {
        let modelData = try buildSyntheticModelData()
        let model = try ByakaranModel.fromData(modelData)
        let (byteChars, _) = ByakaranTokenizer.buildGpt2ByteTables()
        var entries: [String] = ["[\"<unk>\", 0.0]"]
        var seen: Set<String> = ["<unk>"]
        for b in 0..<256 {
            let s = String(byteChars[b])
            if seen.insert(s).inserted {
                let esc = s.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
                entries.append("[\"\(esc)\", -10.0]")
            }
        }
        let json = """
        {
          "pre_tokenizer": { "type": "ByteLevel", "add_prefix_space": false, "use_regex": false },
          "decoder": { "type": "ByteLevel", "add_prefix_space": false, "use_regex": false },
          "added_tokens": [
            { "id": 0, "content": "<pad>", "special": true },
            { "id": 1, "content": "<unk>", "special": true },
            { "id": 2, "content": "<bos>", "special": true },
            { "id": 3, "content": "<eos>", "special": true }
          ],
          "model": {
            "type": "Unigram",
            "unk_id": 1,
            "vocab": [\(entries.joined(separator: ","))]
          }
        }
        """
        let tok = try ByakaranTokenizer.fromJsonString(json)
        let neverDecode = ByakaranGatePolicy(mode: .sentOnly, sentThreshold: 1.1)
        let res = model.correctText(
            tokenizer: tok,
            text: "  विध्यार्थी  परिक्षा|  ",
            opts: ByakaranCorrectionOptions(gateOverride: neverDecode, applyGuard: true, verifyWordDiffs: true)
        )
        XCTAssertTrue(res.earlyExit)
        XCTAssertEqual(res.text, "विद्यार्थी परीक्षा।")
        XCTAssertNotNil(res.diffReport)
        XCTAssertEqual(res.diffReport?.keptCount, 0)
        XCTAssertEqual(res.diffReport?.revertedCount, 0)
    }

    func testConsicaTokenizerRoundtrip() throws {
        let sampleText = "म घर जान्छु।"
        let (byteChars, _) = ByakaranTokenizer.buildGpt2ByteTables()
        var entries: [String] = ["[\"<unk>\", 0.0]"]
        var seen: Set<String> = ["<unk>"]
        for b in 0..<256 {
            let s = String(byteChars[b])
            if seen.insert(s).inserted {
                let esc = s.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
                entries.append("[\"\(esc)\", -10.0]")
            }
        }
        let json = """
        {
          "pre_tokenizer": { "type": "ByteLevel", "add_prefix_space": false, "use_regex": false },
          "decoder": { "type": "ByteLevel", "add_prefix_space": false, "use_regex": false },
          "added_tokens": [
            { "id": 31744, "content": "<pad>", "special": true },
            { "id": 31745, "content": "<unk>", "special": true },
            { "id": 31746, "content": "<bos>", "special": true },
            { "id": 31747, "content": "<eos>", "special": true }
          ],
          "model": {
            "type": "Unigram",
            "unk_id": 0,
            "vocab": [\(entries.joined(separator: ","))]
          }
        }
        """
        let tok = try ByakaranTokenizer.fromJsonString(json)
        let wrapped = tok.encodeWrapped(sampleText)
        XCTAssertEqual(wrapped.first, 31746)
        XCTAssertEqual(wrapped.last, 31747)
        XCTAssertEqual(tok.decode(wrapped, skipSpecial: true), sampleText)
    }

    func testGuardAndDiffVerifyProtectionRules() {
        XCTAssertEqual(ByakaranGuard.byakaranGuard("  म   घर  जान्छु|  "), "म घर जान्छु।")
        XCTAssertEqual(ByakaranGuard.byakaranGuard("राम्रो छ |"), "राम्रो छ ।")
        XCTAssertEqual(ByakaranGuard.byakaranGuard("विध्यार्थी परिक्षा आवस्यक।"), "विद्यार्थी परीक्षा आवश्यक।")

        let regional = ByakaranDiffVerify.verifyWordDiffs(
            srcText: "काठमाण्डौ र शहर का मान्छेहरु छन्।",
            dstText: "काठमाडौं र सहर का मान्छेहरू छन्।"
        )
        XCTAssertEqual(regional.verifiedText, "काठमाण्डौ र शहर का मान्छेहरु छन्।")

        let dandaSpace = ByakaranDiffVerify.verifyWordDiffs(
            srcText: "नेपाल सुन्दर छ ।",
            dstText: "नेपाल सुन्दर छ।"
        )
        XCTAssertEqual(dandaSpace.verifiedText, "नेपाल सुन्दर छ ।")
    }

    func testModelStoreManifestSha256AndGracefulFallback() throws {
        let manifestJson = """
        {
          "version": "v0.1",
          "artifacts": [
            {
              "filename": "\(ByakaranModelStore.modelFileName)",
              "size_bytes": \(ByakaranModelStore.modelSizeBytes),
              "sha256": "\(ByakaranModelStore.modelSha256)"
            }
          ]
        }
        """
        let manifest = try ByakaranModelStore.parseManifest(manifestJson)
        XCTAssertEqual(manifest.version, "v0.1")
        XCTAssertEqual(manifest.artifacts.first?.sha256, ByakaranModelStore.modelSha256)

        let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        XCTAssertFalse(ByakaranModelStore.isReady(in: tmpDir))
        let service = ByakaranFixService(storageDir: tmpDir)
        XCTAssertEqual(service.fixText("विध्यार्थी  परिक्षा|"), "विद्यार्थी परीक्षा।")
    }

    private func buildSyntheticModelData() throws -> Data {
        let d = 16, v = 16, ff = 32, kvDim = 16
        let cfg = ByakaranConfig(
            vocabSize: v, d: d, nEnc: 1, nDec: 1,
            nHeads: 2, nKvHeads: 2, ff: ff, maxLen: 16,
            padId: 0, bosId: 2, eosId: 3
        )
        let b = Byk4Builder(config: cfg)
        let onesD = [Float](repeating: 1, count: d)
        let smallVD = (0..<(v * d)).map { Float(($0 % 7) - 3) * 0.05 }
        let smallDD = (0..<(d * d)).map { Float($0 / d == $0 % d ? 0.1 : 0.01) }
        let small2FFD = [Float](repeating: 0.01, count: 2 * ff * d)
        let smallDF = [Float](repeating: 0.01, count: d * ff)

        b.addTensor(name: "tok_emb.weight", shape: [v, d], dtype: .q8_0, data: Byk4Quant.quantizeQ8_0(smallVD))
        b.addTensor(name: "enc_layers.0.n1.weight", shape: [d], dtype: .fp16, data: Byk4Quant.quantizeFp16(onesD))
        b.addTensor(name: "enc_layers.0.attn.q_proj.weight", shape: [d, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "enc_layers.0.attn.k_proj.weight", shape: [kvDim, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "enc_layers.0.attn.v_proj.weight", shape: [kvDim, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "enc_layers.0.attn.o_proj.weight", shape: [d, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "enc_layers.0.n2.weight", shape: [d], dtype: .fp16, data: Byk4Quant.quantizeFp16(onesD))
        b.addTensor(name: "enc_layers.0.ffn.w12.weight", shape: [2 * ff, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(small2FFD))
        b.addTensor(name: "enc_layers.0.ffn.w3.weight", shape: [d, ff], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDF))
        b.addTensor(name: "enc_norm.weight", shape: [d], dtype: .fp16, data: Byk4Quant.quantizeFp16(onesD))

        b.addTensor(name: "tok_err_head.weight", shape: [1, d], dtype: .fp16, data: Byk4Quant.quantizeFp16([Float](repeating: 0.05, count: d)))
        b.addTensor(name: "tok_err_head.bias", shape: [1], dtype: .fp16, data: Byk4Quant.quantizeFp16([0.5]))
        b.addTensor(name: "sent_err_head.0.weight", shape: [d / 2, 3 * d], dtype: .fp16, data: Byk4Quant.quantizeFp16([Float](repeating: 0.02, count: (d / 2) * 3 * d)))
        b.addTensor(name: "sent_err_head.0.bias", shape: [d / 2], dtype: .fp16, data: Byk4Quant.quantizeFp16([Float](repeating: 0, count: d / 2)))
        b.addTensor(name: "sent_err_head.2.weight", shape: [1, d / 2], dtype: .fp16, data: Byk4Quant.quantizeFp16([Float](repeating: 0.1, count: d / 2)))
        b.addTensor(name: "sent_err_head.2.bias", shape: [1], dtype: .fp16, data: Byk4Quant.quantizeFp16([1.0]))

        b.addTensor(name: "dec_layers.0.n1.weight", shape: [d], dtype: .fp16, data: Byk4Quant.quantizeFp16(onesD))
        b.addTensor(name: "dec_layers.0.self_attn.q_proj.weight", shape: [d, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "dec_layers.0.self_attn.k_proj.weight", shape: [kvDim, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "dec_layers.0.self_attn.v_proj.weight", shape: [kvDim, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "dec_layers.0.self_attn.o_proj.weight", shape: [d, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "dec_layers.0.n2.weight", shape: [d], dtype: .fp16, data: Byk4Quant.quantizeFp16(onesD))
        b.addTensor(name: "dec_layers.0.cross_attn.q_proj.weight", shape: [d, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "dec_layers.0.cross_attn.k_proj.weight", shape: [kvDim, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "dec_layers.0.cross_attn.v_proj.weight", shape: [kvDim, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "dec_layers.0.cross_attn.o_proj.weight", shape: [d, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDD))
        b.addTensor(name: "dec_layers.0.n3.weight", shape: [d], dtype: .fp16, data: Byk4Quant.quantizeFp16(onesD))
        b.addTensor(name: "dec_layers.0.ffn.w12.weight", shape: [2 * ff, d], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(small2FFD))
        b.addTensor(name: "dec_layers.0.ffn.w3.weight", shape: [d, ff], dtype: .q4B128, data: Byk4Quant.quantizeQ4B128(smallDF))
        b.addTensor(name: "dec_norm.weight", shape: [d], dtype: .fp16, data: Byk4Quant.quantizeFp16(onesD))

        b.addTensor(name: "copy_q.weight", shape: [d, d], dtype: .fp16, data: Byk4Quant.quantizeFp16(smallDD))
        b.addTensor(name: "copy_k.weight", shape: [d, d], dtype: .fp16, data: Byk4Quant.quantizeFp16(smallDD))
        b.addTensor(name: "copy_gate.weight", shape: [1, 2 * d], dtype: .fp16, data: Byk4Quant.quantizeFp16([Float](repeating: 0.02, count: 2 * d)))
        b.addTensor(name: "copy_gate.bias", shape: [1], dtype: .fp16, data: Byk4Quant.quantizeFp16([0.0]))
        return try b.finish()
    }
}
