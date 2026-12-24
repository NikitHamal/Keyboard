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

/// Loads `HybridEngine` from packed assets (`s2s.q8_0.gguf`/`s2s.tlmw`, `ctx.q8_0.gguf`/`ctx.tlmw`, `prefixes.bin`, `lex_ne.tlx`, `lex_ne.tsv`, `direct_ne.tsv`, `config.json`, `vocab.json`, `ctx_vocab.txt`).
/// Binary weight, lexicon, and prefix files are memory-mapped with `.mappedIfSafe` to stay well within iOS keyboard extension RAM limits.
public enum TlmLoader {
    public struct LoadResult {
        public let engine: HybridEngine
        public let notes: [String]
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

    /// Loads the engine from a directory containing the packed `assets/tlm/` files.
    public static func load(
        from directoryURL: URL,
        usePrefixes: Bool = true,
        chatKeepEnabled: Bool = true
    ) throws -> LoadResult {
        try load(
            readData: { name in
                let url = directoryURL.appendingPathComponent(name)
                guard FileManager.default.fileExists(atPath: url.path) else {
                    throw TlmLoaderError.missingAsset(name)
                }
                return try Data(contentsOf: url, options: .mappedIfSafe)
            },
            usePrefixes: usePrefixes,
            chatKeepEnabled: chatKeepEnabled
        )
    }

    /// Loads the engine using a custom asset data provider (useful for tests, bundle lookups, or corrupt-table fallback checks).
    public static func load(
        readData: (String) throws -> Data,
        usePrefixes: Bool = true,
        chatKeepEnabled: Bool = true
    ) throws -> LoadResult {
        var notes: [String] = []
        var fingerprint = TlmPrefixTable.Fingerprint()

        func readFirstAvailable(_ names: [String]) throws -> Data {
            var lastError: Error?
            for name in names {
                do {
                    return try readData(name)
                } catch {
                    lastError = error
                }
            }
            throw lastError ?? TlmLoaderError.missingAsset(names.first ?? "")
        }

        func modelFile(_ name: String) throws -> Data {
            let d = try readData(name)
            fingerprint.add(d)
            return d
        }

        func modelFileFirstAvailable(_ names: [String]) throws -> Data {
            let d = try readFirstAvailable(names)
            fingerprint.add(d)
            return d
        }

        let cfgData = try modelFile("config.json")
        let vocabData = try modelFile("vocab.json")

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

        let s2sData = try modelFileFirstAvailable(["s2s.q8_0.gguf", "s2s.tlmw"])
        let neural = try SwiftNeural(
            data: s2sData,
            vocabSrc: srcVocab,
            vocabTgt: tgtVocab,
            maxSrc: maxSrc,
            d: d,
            heads: h,
            nEnc: enc,
            nDec: dec,
            lower: srcVocab.count < 50
        )

        let lexData = try modelFile("lex_ne.tsv")
        var sourceCrc = TlmCRC32()
        sourceCrc.update(lexData)
        let lex: TlmLexiconProtocol
        do {
            let tlxData = try readData("lex_ne.tlx")
            lex = try MappedTlmLexicon(
                data: tlxData,
                expectedSourceSize: lexData.count,
                expectedSourceCRC32: sourceCrc.value
            )
        } catch {
            notes.append("Binary lexicon unavailable, using TSV fallback: \(error)")
            let lexText = String(decoding: lexData, as: UTF8.self)
            lex = TlmLexicon(text: lexText)
        }

        let directData = try modelFile("direct_ne.tsv")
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
        let params = TlmParams.fromConfig((cfg["hybrid"] as? [String: Any]) ?? [:])

        var ctx: TlmCtxScorerProtocol? = nil
        if (cfg["ctx"] as? Bool) == true {
            let ctxVocabData = try readData("ctx_vocab.txt")
            let ctxVocabText = String(decoding: ctxVocabData, as: UTF8.self)
            var words = ctxVocabText.split(separator: "\n", omittingEmptySubsequences: false).map { s -> String in
                if s.hasSuffix("\r") { return String(s.dropLast()) }
                return String(s)
            }
            while words.last?.isEmpty == true {
                words.removeLast()
            }
            let ctxData = try readFirstAvailable(["ctx.q8_0.gguf", "ctx.tlmw"])
            let ctxHeads = (cfg["ctx_heads"] as? Int) ?? 4
            ctx = try SwiftCtx(data: ctxData, words: words, heads: ctxHeads)
        }

        let engine = HybridEngine(
            neural: neural,
            lexicon: lex,
            direct: direct,
            keep: keep,
            suffixes: suffixes,
            join: join,
            params: params,
            ctx: ctx,
            keepTiers: keepTiers,
            chatKeepEnabled: chatKeepEnabled
        )
        engine.modelFingerprint = fingerprint.value
        engine.definitive = definitive

        if usePrefixes {
            do {
                let prefixData = try readData("prefixes.bin")
                engine.prefixes = try TlmPrefixTable(data: prefixData, fingerprint: fingerprint.value)
            } catch {
                notes.append("Prefix table unavailable, using live inference: \(error)")
            }
        }

        // Exercise context scoring and both ranking modes before the first real keystroke.
        _ = try? engine.suggest(left: "राम ", roman: "namaste", deep: false)
        _ = try? engine.suggest(left: "", roman: "ma", deep: false)

        return LoadResult(engine: engine, notes: notes)
    }
}
