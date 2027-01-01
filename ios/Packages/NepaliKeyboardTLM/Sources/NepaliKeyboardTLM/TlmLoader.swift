import Foundation

public enum TlmLoaderError: Error, CustomStringConvertible {
    case invalidJSON(String)
    case missingField(String)
    case missingAsset(String)

    public var description: String {
        switch self {
        case .invalidJSON(let file): return "Invalid JSON in \(file)"
        case .missingField(let field): return "Missing required field: \(field)"
        case .missingAsset(let name): return "Missing model asset: \(name)"
        }
    }
}

/// Loads `HybridEngine` from packed assets (`s2s.q8_0.gguf`, `ctx.q8_0.gguf`, `prefixes.bin`, `lex_ne.tlx`, `lex_ne.tsv`, `direct_ne.tsv`, `config.json`, `vocab.json`, `ctx_vocab.txt`).
/// Binary weight, lexicon, and prefix files are memory-mapped with `.mappedIfSafe` to stay well within iOS keyboard extension RAM limits.
public enum TlmLoader {
    public struct LoadResult: @unchecked Sendable {
        public let engine: HybridEngine
        public let notes: [String]
    }

    private struct LexiconLoadOutcome: @unchecked Sendable {
        let tsvData: Data?
        let lexicon: TlmLexiconProtocol
        let notes: [String]
    }

    private struct NeuralLoadOutcome: @unchecked Sendable {
        let s2sData: Data
        let neural: SwiftNeural
    }

    private struct DirectLoadOutcome: Sendable {
        let directData: Data
        let direct: [String: [String]]
        let definitive: Set<String>
    }

    private enum PrefixesReadOutcome: Sendable {
        case skipped
        case loaded(Data)
        case failed(Error)
    }

    private static func parseKeepTiers(_ cfg: [String: Any]) -> [String: Set<String>] {
        guard let tiersObj = cfg["keep_tiers"] as? [String: Any] else { return [:] }
        var out: [String: Set<String>] = [:]
        for (tier, value) in tiersObj {
            if let list = value as? [String] {
                out[tier] = Set(list)
            }
        }
        return out
    }

    private static func decodeBinaryLexicon(
        _ data: Data,
        expectedSourceSize: Int,
        expectedSourceCRC32: UInt32
    ) throws -> TlmLexiconProtocol {
        if data.count >= 4 {
            let isTlx2 = data.withUnsafeBytes { raw -> Bool in
                guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return false }
                return base[0] == UInt8(ascii: "T")
                    && base[1] == UInt8(ascii: "L")
                    && base[2] == UInt8(ascii: "X")
                    && base[3] == UInt8(ascii: "2")
            }
            if isTlx2 {
                return try MappedTlmLexicon(
                    data: data,
                    expectedSourceSize: expectedSourceSize,
                    expectedSourceCRC32: expectedSourceCRC32
                )
            }
        }
        return try TlmLexicon(
            tlx1Data: data,
            expectedSourceSize: expectedSourceSize,
            expectedSourceCRC32: expectedSourceCRC32
        )
    }

    private static func loadLexicon(
        readData: @Sendable (String) throws -> Data,
        readLexiconCache: (@Sendable () -> Data?)?,
        writeLexiconCache: (@Sendable (Data) -> Void)?
    ) throws -> LexiconLoadOutcome {
        var cacheError: Error? = nil
        var cachedData: Data? = nil

        // Fast path 1: canonical TLX2 v2 in on-device cache — O(1) 192-byte header CRC32, zero TSV read.
        if let readLexiconCache, let data = readLexiconCache() {
            if MappedTlmLexicon.isTlx2V2(data) {
                do {
                    let lex = try MappedTlmLexicon(data: data)
                    return LexiconLoadOutcome(tsvData: nil, lexicon: lex, notes: [])
                } catch {
                    cacheError = error
                }
            } else {
                cachedData = data
            }
        }

        // Fast path 2: canonical TLX2 v2 bundled as lex_ne.tlx — O(1) 192-byte header CRC32, zero TSV read.
        var bundledData: Data? = nil
        var bundleError: Error? = nil
        do {
            let tlxData = try readData("lex_ne.tlx")
            if MappedTlmLexicon.isTlx2V2(tlxData) {
                let lex = try MappedTlmLexicon(data: tlxData)
                return LexiconLoadOutcome(tsvData: nil, lexicon: lex, notes: [])
            }
            bundledData = tlxData
        } catch {
            bundleError = error
        }

        // Fallback: read lex_ne.tsv once for legacy TLX1 validation or TSV parsing.
        let lexData = try readData("lex_ne.tsv")
        var sourceCrc = TlmCRC32()
        sourceCrc.update(lexData)
        let sourceSize = lexData.count
        let sourceCrcValue = sourceCrc.value

        if let cachedData {
            do {
                let lex = try decodeBinaryLexicon(
                    cachedData,
                    expectedSourceSize: sourceSize,
                    expectedSourceCRC32: sourceCrcValue
                )
                return LexiconLoadOutcome(tsvData: lexData, lexicon: lex, notes: [])
            } catch {
                cacheError = error
            }
        }

        var notes: [String] = []
        if let bundledData {
            do {
                let lex = try decodeBinaryLexicon(
                    bundledData,
                    expectedSourceSize: sourceSize,
                    expectedSourceCRC32: sourceCrcValue
                )
                return LexiconLoadOutcome(tsvData: lexData, lexicon: lex, notes: [])
            } catch {
                let reason = cacheError ?? error
                notes.append("Binary lexicon unavailable, using TSV fallback: \(reason)")
            }
        } else {
            let reason = cacheError ?? bundleError ?? TlmLoaderError.missingAsset("lex_ne.tlx")
            notes.append("Binary lexicon unavailable, using TSV fallback: \(reason)")
        }

        let lexText = String(decoding: lexData, as: UTF8.self)
        let lex = TlmLexicon(text: lexText)
        if let writeLexiconCache {
            Task.detached(priority: .utility) {
                let encoded = lex.encodeTlx1(sourceSize: sourceSize, sourceCRC32: sourceCrcValue)
                writeLexiconCache(encoded)
            }
        }
        return LexiconLoadOutcome(tsvData: lexData, lexicon: lex, notes: notes)
    }

    private static func loadNeural(
        readData: @Sendable (String) throws -> Data,
        srcVocab: [String],
        tgtVocab: [String],
        maxSrc: Int,
        d: Int,
        heads: Int,
        nEnc: Int,
        nDec: Int
    ) throws -> NeuralLoadOutcome {
        let s2sData = try readData("s2s.q8_0.gguf")
        let neural = try SwiftNeural(
            data: s2sData,
            vocabSrc: srcVocab,
            vocabTgt: tgtVocab,
            maxSrc: maxSrc,
            d: d,
            heads: heads,
            nEnc: nEnc,
            nDec: nDec,
            lower: srcVocab.count < 50
        )
        return NeuralLoadOutcome(s2sData: s2sData, neural: neural)
    }

    private static func loadCtx(
        readData: @Sendable (String) throws -> Data,
        hasCtx: Bool,
        ctxHeads: Int
    ) throws -> SwiftCtx? {
        guard hasCtx else { return nil }
        let ctxVocabData = try readData("ctx_vocab.txt")
        let ctxVocabText = String(decoding: ctxVocabData, as: UTF8.self)
        var words = ctxVocabText.split(separator: "\n", omittingEmptySubsequences: false).map { s -> String in
            if s.hasSuffix("\r") { return String(s.dropLast()) }
            return String(s)
        }
        while words.last?.isEmpty == true {
            words.removeLast()
        }
        let ctxData = try readData("ctx.q8_0.gguf")
        return try SwiftCtx(data: ctxData, words: words, heads: ctxHeads)
    }

    private static func loadDirect(
        readData: @Sendable (String) throws -> Data
    ) throws -> DirectLoadOutcome {
        let directData = try readData("direct_ne.tsv")
        let directText = String(decoding: directData, as: UTF8.self)
        var direct: [String: [String]] = [:]
        var definitive: Set<String> = []
        directText.enumerateLines { line, _ in
            let parts = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
            if parts.count >= 2 {
                var vals = Array(parts.dropFirst())
                if vals[0].hasPrefix("!") {
                    vals[0] = String(vals[0].dropFirst())
                    definitive.insert(parts[0])
                }
                direct[parts[0]] = vals
            }
        }
        return DirectLoadOutcome(directData: directData, direct: direct, definitive: definitive)
    }

    private static func loadPrefixesData(
        readData: @Sendable (String) throws -> Data,
        usePrefixes: Bool
    ) -> PrefixesReadOutcome {
        guard usePrefixes else { return .skipped }
        do {
            return .loaded(try readData("prefixes.bin"))
        } catch {
            return .failed(error)
        }
    }

    /// Loads the engine from a directory containing the packed `assets/tlm/` files.
    /// Pass `bundleStamp` in production app extensions to skip full-asset ~17 MB CRC32 scanning
    /// on immutable signed bundle assets (using O(1) `TLX2` header CRC32 + structural bounds checks).
    public static func load(
        from directoryURL: URL,
        usePrefixes: Bool = true,
        chatKeepEnabled: Bool = true,
        lexiconCacheURL: URL? = nil,
        bundleStamp: String? = nil
    ) async throws -> LoadResult {
        let readCache: (@Sendable () -> Data?)? = lexiconCacheURL.map { cacheURL in
            { @Sendable in TlmLexiconCache.read(from: cacheURL) }
        }
        let writeCache: (@Sendable (Data) -> Void)? = lexiconCacheURL.map { cacheURL in
            { @Sendable data in _ = TlmLexiconCache.writeAtomically(data, to: cacheURL) }
        }
        return try await load(
            readData: { name in
                let url = directoryURL.appendingPathComponent(name)
                guard FileManager.default.fileExists(atPath: url.path) else {
                    throw TlmLoaderError.missingAsset(name)
                }
                return try Data(contentsOf: url, options: .mappedIfSafe)
            },
            usePrefixes: usePrefixes,
            chatKeepEnabled: chatKeepEnabled,
            readLexiconCache: readCache,
            writeLexiconCache: writeCache,
            bundleStamp: bundleStamp
        )
    }

    /// Loads the engine using a custom asset data provider (useful for tests, bundle lookups, or corrupt-table fallback checks).
    public static func load(
        readData: @escaping @Sendable (String) throws -> Data,
        usePrefixes: Bool = true,
        chatKeepEnabled: Bool = true,
        readLexiconCache: (@Sendable () -> Data?)? = nil,
        writeLexiconCache: (@Sendable (Data) -> Void)? = nil,
        bundleStamp: String? = nil
    ) async throws -> LoadResult {
        // Start lexicon loading immediately so its I/O and map population overlap with JSON, neural, and ctx setup.
        async let lexTask = loadLexicon(
            readData: readData,
            readLexiconCache: readLexiconCache,
            writeLexiconCache: writeLexiconCache
        )

        let cfgData = try readData("config.json")
        let vocabData = try readData("vocab.json")

        guard let cfg = try JSONSerialization.jsonObject(with: cfgData) as? [String: Any] else {
            throw TlmLoaderError.invalidJSON("config.json")
        }
        guard let vocab = try JSONSerialization.jsonObject(with: vocabData) as? [String: Any] else {
            throw TlmLoaderError.invalidJSON("vocab.json")
        }
        guard let m = cfg["cfg"] as? [String: Any],
              let srcVocab = vocab["src"] as? [String],
              let tgtVocab = vocab["tgt"] as? [String],
              let maxSrc = cfg["max_src"] as? Int,
              let d = m["d"] as? Int,
              let h = m["h"] as? Int,
              let enc = m["enc"] as? Int,
              let dec = m["dec"] as? Int else {
            throw TlmLoaderError.missingField("cfg/vocab dimensions")
        }

        let hasCtx = (cfg["ctx"] as? Bool) == true
        let ctxHeads = (cfg["ctx_heads"] as? Int) ?? 4

        async let neuralTask = loadNeural(
            readData: readData,
            srcVocab: srcVocab,
            tgtVocab: tgtVocab,
            maxSrc: maxSrc,
            d: d,
            heads: h,
            nEnc: enc,
            nDec: dec
        )
        async let ctxTask = loadCtx(
            readData: readData,
            hasCtx: hasCtx,
            ctxHeads: ctxHeads
        )
        async let directTask = loadDirect(readData: readData)
        async let prefixesTask = loadPrefixesData(readData: readData, usePrefixes: usePrefixes)

        let neuralOutcome = try await neuralTask
        let lexOutcome = try await lexTask
        let directOutcome = try await directTask
        let ctx = try await ctxTask
        let prefixesOutcome = await prefixesTask

        let fastBundleMode = (bundleStamp != nil)
        var fingerprint: TlmPrefixTable.Fingerprint? = nil
        if !fastBundleMode {
            var fp = TlmPrefixTable.Fingerprint()
            fp.add(cfgData)
            fp.add(vocabData)
            fp.add(neuralOutcome.s2sData)
            let tsvForFp = try lexOutcome.tsvData ?? readData("lex_ne.tsv")
            fp.add(tsvForFp)
            fp.add(directOutcome.directData)
            fingerprint = fp
        }

        var notes = lexOutcome.notes

        let hybridCfg = (cfg["hybrid"] as? [String: Any]) ?? [:]
        var freqTab: TlmFreqTab? = nil
        if let freqName = hybridCfg["freq_tab"] as? String, !freqName.isEmpty {
            do {
                let freqData = try readData(freqName)
                let parsed = try TlmFreqTab(data: freqData)
                fingerprint?.add(freqData)
                freqTab = parsed
            } catch {
                notes.append("Frequency table unavailable, scoring with the lexicon: \(error)")
            }
        }

        // Preserve deterministic key ordering for suffixes (matching config.json).
        var suffixes: [(String, String)] = []
        if let sufDict = cfg["suffixes"] as? [String: String] {
            for (k, v) in sufDict.sorted(by: { $0.key < $1.key }) {
                suffixes.append((k, v))
            }
        }
        let join = Set((cfg["join"] as? [String]) ?? [])
        let keep = Set((cfg["keep"] as? [String]) ?? [])
        let keepTiers = parseKeepTiers(cfg)
        let params = TlmParams.fromConfig(hybridCfg)

        let engine = HybridEngine(
            neural: neuralOutcome.neural,
            lexicon: lexOutcome.lexicon,
            direct: directOutcome.direct,
            keep: keep,
            suffixes: suffixes,
            join: join,
            params: params,
            ctx: ctx,
            keepTiers: keepTiers,
            chatKeepEnabled: chatKeepEnabled
        )
        if let fingerprint {
            engine.modelFingerprint = fingerprint.value
        }
        engine.freqTab = freqTab
        engine.definitive = directOutcome.definitive

        switch prefixesOutcome {
        case .skipped:
            break
        case .loaded(let prefixData):
            do {
                let table: TlmPrefixTable
                if fastBundleMode {
                    table = try TlmPrefixTable(data: prefixData, expectedFingerprint: nil, verifyChecksum: false)
                    engine.modelFingerprint = table.fingerprint
                } else {
                    table = try TlmPrefixTable(data: prefixData, fingerprint: fingerprint!.value)
                }
                engine.prefixes = table
            } catch {
                notes.append("Prefix table unavailable, using live inference: \(error)")
            }
        case .failed(let error):
            notes.append("Prefix table unavailable, using live inference: \(error)")
        }

        // Exercise context scoring and both ranking modes before the first real keystroke.
        _ = try? engine.suggest(left: "राम ", roman: "namaste", deep: false)
        _ = try? engine.suggest(left: "", roman: "ma", deep: false)

        return LoadResult(engine: engine, notes: notes)
    }
}
