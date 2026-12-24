import Foundation

/// Single Devanagari-to-Latin restoration performed by ``DictationEnglishKeepPostprocessor``.
public struct DictationEnglishKeepReplacement: Equatable, Sendable {
    public let originalDevanagari: String
    public let restoredLatin: String

    public init(originalDevanagari: String, restoredLatin: String) {
        self.originalDevanagari = originalDevanagari
        self.restoredLatin = restoredLatin
    }
}

/// Result of applying ``DictationEnglishKeepPostprocessor`` to an iOS dictation transcript.
public struct DictationEnglishKeepResult: Equatable, Sendable {
    public let originalText: String
    public let text: String
    public let replacements: [DictationEnglishKeepReplacement]

    public var hasReplacements: Bool { !replacements.isEmpty }
    public var replacementCount: Int { replacements.count }

    public init(
        originalText: String,
        text: String,
        replacements: [DictationEnglishKeepReplacement]
    ) {
        self.originalText = originalText
        self.text = text
        self.replacements = replacements
    }
}

/// Parsed `keep` and `keep_tiers.chat` lists from `config.json`.
public struct TlmKeepWordsConfig: Equatable, Sendable {
    public let keep: [String]
    public let chatKeep: [String]

    public init(keep: [String] = [], chatKeep: [String] = []) {
        self.keep = keep
        self.chatKeep = chatKeep
    }

    public func words(includeChatKeep: Bool) -> [String] {
        includeChatKeep ? (keep + chatKeep) : keep
    }
}

/// Lightweight, offline English-keep post-processor for iOS Nepali dictation transcripts.
///
/// Mirrors Android's `AsrEnglishKeepPostprocessor` using `TlmKeys.hdkey`, `TlmKeys.dkey`,
/// and `TlmKeys.rkey` plus the shared `config.json` keep lists so Android and iOS dictation
/// produce consistent Nepanglish output while protecting native Nepali words from collisions.
public final class DictationEnglishKeepPostprocessor: @unchecked Sendable {
    private let exactHdMap: [String: String]
    private let fuzzyDkeyMap: [String: String]
    private let phraseHdMap: [String: String]
    private let phraseDkeyMap: [String: String]

    public static let minFuzzyDkeyLen = 4
    public static let minDynamicLatinLen = 5
    public static let minDynamicRkeyLen = 5

    public static let `default` = DictationEnglishKeepPostprocessor()

    public init(extraKeepWords: [String] = []) {
        var exact: [String: String] = [:]
        var fuzzy: [String: String] = [:]

        for entry in Self.singleWordEntries {
            for seed in entry.devaSeeds {
                let hd = TlmKeys.hdkey(seed)
                if !hd.isEmpty && !Self.protectedHdKeys.contains(hd) && exact[hd] == nil {
                    exact[hd] = entry.latin
                }
                let dk = TlmKeys.dkey(seed)
                if dk.count >= Self.minFuzzyDkeyLen && !Self.protectedDKeys.contains(dk) && fuzzy[dk] == nil {
                    fuzzy[dk] = entry.latin
                }
            }
        }

        for rawWord in extraKeepWords {
            let word = rawWord.trimmingCharacters(in: .whitespacesAndNewlines)
            guard word.count >= Self.minDynamicLatinLen, Self.isPlainAsciiWord(word) else { continue }
            let rk = TlmKeys.rkey(word)
            if rk.count >= Self.minDynamicRkeyLen && !Self.protectedDKeys.contains(rk) && fuzzy[rk] == nil {
                fuzzy[rk] = word
            }
            if let seeds = Self.dynamicDevanagariSeeds[word.lowercased()] {
                for seed in seeds {
                    let hd = TlmKeys.hdkey(seed)
                    if !hd.isEmpty && !Self.protectedHdKeys.contains(hd) && exact[hd] == nil {
                        exact[hd] = word
                    }
                    let dk = TlmKeys.dkey(seed)
                    if dk.count >= Self.minFuzzyDkeyLen && !Self.protectedDKeys.contains(dk) && fuzzy[dk] == nil {
                        fuzzy[dk] = word
                    }
                }
            }
        }

        var pHd: [String: String] = [:]
        var pDk: [String: String] = [:]
        for entry in Self.phraseEntries {
            for seed in entry.devaSeeds {
                let parts = seed.split(separator: " ").map(String.init)
                guard parts.count == 2 else { continue }
                let hk = "\(TlmKeys.hdkey(parts[0])) \(TlmKeys.hdkey(parts[1]))"
                if pHd[hk] == nil {
                    pHd[hk] = entry.latin
                }
                let dk0 = TlmKeys.dkey(parts[0])
                let dk1 = TlmKeys.dkey(parts[1])
                if !dk0.isEmpty && !dk1.isEmpty && (dk0.count + dk1.count) >= Self.minFuzzyDkeyLen {
                    let key = "\(dk0) \(dk1)"
                    if pDk[key] == nil {
                        pDk[key] = entry.latin
                    }
                }
            }
        }

        self.exactHdMap = exact
        self.fuzzyDkeyMap = fuzzy
        self.phraseHdMap = pHd
        self.phraseDkeyMap = pDk
    }

    public static func parseConfig(data: Data) -> TlmKeepWordsConfig {
        struct KeepTiersDTO: Decodable {
            let chat: [String]?
        }
        struct ConfigDTO: Decodable {
            let keep: [String]?
            let keepTiers: KeepTiersDTO?

            enum CodingKeys: String, CodingKey {
                case keep
                case keepTiers = "keep_tiers"
            }
        }

        guard let dto = try? JSONDecoder().decode(ConfigDTO.self, from: data) else {
            return TlmKeepWordsConfig()
        }
        return TlmKeepWordsConfig(
            keep: dto.keep ?? [],
            chatKeep: dto.keepTiers?.chat ?? []
        )
    }

    public static func fromConfig(
        _ config: TlmKeepWordsConfig,
        includeChatKeep: Bool,
        extraWords: [String] = []
    ) -> DictationEnglishKeepPostprocessor {
        var combined = config.words(includeChatKeep: includeChatKeep)
        if !extraWords.isEmpty {
            combined.append(contentsOf: extraWords)
        }
        return DictationEnglishKeepPostprocessor(extraKeepWords: combined)
    }

    public static func loadFromBundle(
        bundle: Bundle = .main,
        includeChatKeep: Bool = true
    ) -> DictationEnglishKeepPostprocessor {
        guard let url = bundle.url(forResource: "config", withExtension: "json"),
              let data = try? Data(contentsOf: url) else {
            return .default
        }
        let config = parseConfig(data: data)
        return fromConfig(config, includeChatKeep: includeChatKeep)
    }

    public func apply(_ text: String) -> DictationEnglishKeepResult {
        if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return DictationEnglishKeepResult(originalText: text, text: text, replacements: [])
        }
        let tokens = Self.tokenizePreservingWhitespace(text)
        var out = ""
        out.reserveCapacity(text.count + 16)
        var replacements: [DictationEnglishKeepReplacement] = []

        var i = 0
        while i < tokens.count {
            let tok = tokens[i]
            if tok.isWhitespace {
                out.append(tok.raw)
                i += 1
                continue
            }

            if i + 2 < tokens.count &&
                tokens[i + 1].isWhitespace &&
                !tokens[i + 1].raw.contains("\n") &&
                !tokens[i + 2].isWhitespace
            {
                let w1 = Self.splitEdgePunctuation(tok.raw)
                let w2 = Self.splitEdgePunctuation(tokens[i + 2].raw)
                if w1.trailing.isEmpty && w2.leading.isEmpty &&
                    Self.containsDevanagari(w1.core) && Self.containsDevanagari(w2.core),
                    let phraseMatch = lookupTwoWordPhrase(w1.core, w2.core)
                {
                    out.append(w1.leading)
                    out.append(phraseMatch)
                    out.append(w2.trailing)
                    replacements.append(
                        DictationEnglishKeepReplacement(
                            originalDevanagari: "\(w1.core) \(w2.core)",
                            restoredLatin: phraseMatch
                        )
                    )
                    i += 3
                    continue
                }
            }

            let parts = Self.splitEdgePunctuation(tok.raw)
            if !parts.core.isEmpty && Self.containsDevanagari(parts.core),
               let match = lookupSingleWord(parts.core)
            {
                out.append(parts.leading)
                out.append(match)
                out.append(parts.trailing)
                replacements.append(
                    DictationEnglishKeepReplacement(
                        originalDevanagari: parts.core,
                        restoredLatin: match
                    )
                )
                i += 1
                continue
            }

            out.append(tok.raw)
            i += 1
        }

        let finalText = replacements.isEmpty ? text : out
        return DictationEnglishKeepResult(
            originalText: text,
            text: finalText,
            replacements: replacements
        )
    }

    private func lookupSingleWord(_ devaWord: String) -> String? {
        let hd = TlmKeys.hdkey(devaWord)
        guard !hd.isEmpty, !Self.protectedHdKeys.contains(hd) else { return nil }

        if let exact = exactHdMap[hd] {
            return exact
        }

        let dk = TlmKeys.dkey(devaWord)
        if dk.count >= Self.minFuzzyDkeyLen && !Self.protectedDKeys.contains(dk),
           let fuzzy = fuzzyDkeyMap[dk]
        {
            return fuzzy
        }

        for suffix in Self.attachableNepaliSuffixes {
            if devaWord.count > suffix.count + 1 && devaWord.hasSuffix(suffix) {
                let stem = String(devaWord.dropLast(suffix.count))
                let stemHd = TlmKeys.hdkey(stem)
                if stemHd.isEmpty || Self.protectedHdKeys.contains(stemHd) { continue }
                if let exactStem = exactHdMap[stemHd] {
                    return exactStem + suffix
                }
                let stemDk = TlmKeys.dkey(stem)
                if stemDk.count >= Self.minFuzzyDkeyLen && !Self.protectedDKeys.contains(stemDk),
                   let fuzzyStem = fuzzyDkeyMap[stemDk]
                {
                    return fuzzyStem + suffix
                }
            }
        }

        return nil
    }

    private func lookupTwoWordPhrase(_ w1: String, _ w2: String) -> String? {
        let hd1 = TlmKeys.hdkey(w1)
        let hd2 = TlmKeys.hdkey(w2)
        if let hit = phraseHdMap["\(hd1) \(hd2)"] {
            return hit
        }

        for suffix in Self.attachableNepaliSuffixes {
            if w2.count > suffix.count + 1 && w2.hasSuffix(suffix) {
                let stem2 = String(w2.dropLast(suffix.count))
                let stemHd2 = TlmKeys.hdkey(stem2)
                if let hit = phraseHdMap["\(hd1) \(stemHd2)"] {
                    return hit + suffix
                }
                let dk1 = TlmKeys.dkey(w1)
                let stemDk2 = TlmKeys.dkey(stem2)
                if !dk1.isEmpty && !stemDk2.isEmpty, let hit = phraseDkeyMap["\(dk1) \(stemDk2)"] {
                    return hit + suffix
                }
            }
        }

        let dk1 = TlmKeys.dkey(w1)
        let dk2 = TlmKeys.dkey(w2)
        if !dk1.isEmpty && !dk2.isEmpty, let hit = phraseDkeyMap["\(dk1) \(dk2)"] {
            return hit
        }
        return nil
    }

    private struct RawToken {
        let raw: String
        let isWhitespace: Bool
    }

    private struct PunctSplit {
        let leading: String
        let core: String
        let trailing: String
    }

    private struct SeedEntry {
        let latin: String
        let devaSeeds: [String]
    }

    private static let attachableNepaliSuffixes: [String] = [
        "हरूलाई", "हरुलाई",
        "हरूमा", "हरुमा",
        "हरूको", "हरुको",
        "हरूका", "हरुका",
        "हरूकी", "हरुकी",
        "हरूले", "हरुले",
        "हरूबाट", "हरुबाट",
        "हरूसँग", "हरुसँग",
        "हरू", "हरु",
        "लाई", "बाट", "सँग", "देखि", "सम्म",
        "को", "का", "की", "मा", "ले",
    ]

    private static let protectedNepaliWords: [String] = [
        "नेपाल", "नेपाली", "काठमाडौँ", "काठमाडौं", "पोखरा", "ललितपुर", "भक्तपुर",
        "पालन", "दत्त", "खल्ती", "दराज", "नागरिक", "लोकसेवा", "कल", "कम", "काम",
        "नाम", "राम", "घर", "दिन", "रात", "पानी", "पनि", "मेरो", "तिम्रो", "हाम्रो",
        "तपाईं", "तिमी", "उनी", "हामी", "के", "कहाँ", "कहिले", "किन", "कस्तो", "हो",
        "छ", "छन्", "छु", "थियो", "भने", "तर", "अनि", "र", "वा", "मा", "को", "ले",
        "बाट", "लाई", "सँग", "पर्छ", "पर्ने", "गर्ने", "गरेको", "गर्न", "भन्नु", "लेख्न",
        "पढ्न", "जान", "आउन", "खान", "बस्न", "हेर्न", "सुन्न", "बोल्न", "ठिक", "राम्रो",
        "नराम्रो", "धेरै", "थोरै", "आज", "भोलि", "हिजो", "अहिले", "पछि", "अघि",
        "समय", "पैसा", "सडक", "बजार", "विद्यालय", "अस्पताल", "सरकार", "देश", "भाषा",
    ]

    private static let protectedHdKeys: Set<String> = Set(protectedNepaliWords.map { TlmKeys.hdkey($0) })
    private static let protectedDKeys: Set<String> = Set(protectedNepaliWords.map { TlmKeys.dkey($0) }.filter { !$0.isEmpty })

    private static let dynamicDevanagariSeeds: [String: [String]] = [
        "answer": ["आन्सर", "एन्सर"],
        "cringe": ["क्रिन्ज", "क्रिञ्ज"],
        "electron": ["इलेक्ट्रोन", "इलेक्ट्रन"],
        "lowkey": ["लोकी", "लोकि"],
        "maths": ["म्याथ्स", "मैथ्स"],
        "paper": ["पेपर"],
    ]

    private static let phraseEntries: [SeedEntry] = [
        SeedEntry(latin: "WiFi", devaSeeds: ["वाइ फाइ", "वाई फाई", "वाइ फाई", "वाई फाइ"]),
        SeedEntry(latin: "QR", devaSeeds: ["क्यु आर", "क्यू आर", "क्यु आर्"]),
        SeedEntry(latin: "eSewa", devaSeeds: ["इ सेवा", "ई सेवा"]),
        SeedEntry(latin: "email", devaSeeds: ["इ मेल", "ई मेल"]),
        SeedEntry(latin: "YouTube", devaSeeds: ["यु ट्युब", "यू ट्युब", "यु टुब"]),
        SeedEntry(latin: "ChatGPT", devaSeeds: ["च्याट जिपिटी", "च्याट जीपीटी", "च्याट जिपिटि"]),
        SeedEntry(latin: "Google Meet", devaSeeds: ["गुगल मिट", "गुगल मीट"]),
        SeedEntry(latin: "screenshot", devaSeeds: ["स्क्रिन सट", "स्क्रीन सट", "स्क्रिन शट", "स्क्रीन शट"]),
        SeedEntry(latin: "homework", devaSeeds: ["होम वर्क", "होम वर्क्"]),
        SeedEntry(latin: "login", devaSeeds: ["लग इन", "लग इन्"]),
        SeedEntry(latin: "logout", devaSeeds: ["लग आउट", "लग आउत्"]),
        SeedEntry(latin: "signup", devaSeeds: ["साइन अप", "साईन अप"]),
        SeedEntry(latin: "iPhone", devaSeeds: ["आइ फोन", "आई फोन"]),
        SeedEntry(latin: "iPad", devaSeeds: ["आइ प्याड", "आई प्याड"]),
        SeedEntry(latin: "WorldLink", devaSeeds: ["वर्ल्ड लिंक", "वर्ड लिंक", "वर्ल्ड लिङ्क", "वर्ड लिङ्क"]),
        SeedEntry(latin: "Ncell", devaSeeds: ["एन सेल"]),
        SeedEntry(latin: "NTC", devaSeeds: ["एन टि सी", "एन टी सी"]),
        SeedEntry(latin: "Fonepay", devaSeeds: ["फोन पे"]),
    ]

    private static let singleWordEntries: [SeedEntry] = [
        SeedEntry(latin: "WiFi", devaSeeds: ["वाइफाइ", "वाईफाई", "वाइफाई", "वाईफाइ", "वाइफाय"]),
        SeedEntry(latin: "QR", devaSeeds: ["क्युआर", "क्यूआर", "क्युआर्"]),
        SeedEntry(latin: "eSewa", devaSeeds: ["इसेवा", "ईसेवा"]),
        SeedEntry(latin: "assignment", devaSeeds: ["असाइनमेन्ट", "असाईनमेन्ट", "असाइनमेंट", "असाइन्मेन्ट"]),
        SeedEntry(latin: "meeting", devaSeeds: ["मीटिङ", "मिटिङ", "मीटिंग", "मिटिंग", "मिटिङ्ग", "मीटिङ्ग"]),
        SeedEntry(latin: "Fonepay", devaSeeds: ["फोनपे", "फोनपेय"]),
        SeedEntry(latin: "WorldLink", devaSeeds: ["वर्ल्डलिंक", "वर्ल्डलिङ्क", "वर्डलिंक", "वर्डलिङ्क"]),
        SeedEntry(latin: "Vianet", devaSeeds: ["भायानेट", "भयानेट"]),
        SeedEntry(latin: "Ncell", devaSeeds: ["एनसेल"]),
        SeedEntry(latin: "NTC", devaSeeds: ["एनटीसी", "एनटिसि"]),
        SeedEntry(latin: "YouTube", devaSeeds: ["युट्युब", "यूट्युब", "युटुब", "यूट्यूब"]),
        SeedEntry(latin: "Facebook", devaSeeds: ["फेसबुक", "फेस्बुक"]),
        SeedEntry(latin: "Instagram", devaSeeds: ["इन्स्टाग्राम", "इन्सटाग्राम", "इंस्टाग्राम"]),
        SeedEntry(latin: "Messenger", devaSeeds: ["मेसेन्जर", "म्यासेन्जर", "मेसेञ्जर"]),
        SeedEntry(latin: "WhatsApp", devaSeeds: ["ह्वाट्सएप", "वाट्सएप", "व्हाट्सएप", "ह्वाट्सएप्प"]),
        SeedEntry(latin: "TikTok", devaSeeds: ["टिकटक", "टिकटोक", "टीकटक"]),
        SeedEntry(latin: "Google", devaSeeds: ["गुगल", "गूगल"]),
        SeedEntry(latin: "Gmail", devaSeeds: ["जिमेल", "जीमेल"]),
        SeedEntry(latin: "GitHub", devaSeeds: ["गिटहब", "गीटहब"]),
        SeedEntry(latin: "ChatGPT", devaSeeds: ["च्याटजिपिटी", "च्याटजीपीटी", "च्याटजिपिटि"]),
        SeedEntry(latin: "Zoom", devaSeeds: ["जुम", "जूम"]),
        SeedEntry(latin: "Android", devaSeeds: ["एन्ड्रोइड", "एंड्रोइड", "एन्ड्रोएड"]),
        SeedEntry(latin: "iOS", devaSeeds: ["आइओएस", "आईओएस"]),
        SeedEntry(latin: "iPhone", devaSeeds: ["आइफोन", "आईफोन"]),
        SeedEntry(latin: "iPad", devaSeeds: ["आइप्याड", "आईप्याड"]),
        SeedEntry(latin: "internet", devaSeeds: ["इन्टरनेट", "इंटरनेट"]),
        SeedEntry(latin: "password", devaSeeds: ["पासवर्ड", "पास्वर्ड"]),
        SeedEntry(latin: "OTP", devaSeeds: ["ओटीपी", "ओटिप", "ओटिपी"]),
        SeedEntry(latin: "email", devaSeeds: ["इमेल", "ईमेल"]),
        SeedEntry(latin: "message", devaSeeds: ["मेसेज", "म्यासेज"]),
        SeedEntry(latin: "download", devaSeeds: ["डाउनलोड", "डाऊनलोड"]),
        SeedEntry(latin: "upload", devaSeeds: ["अपलोड"]),
        SeedEntry(latin: "update", devaSeeds: ["अपडेट", "अप्डेट"]),
        SeedEntry(latin: "software", devaSeeds: ["सफ्टवेयर", "सोफ्टवेयर", "सफ्टवेर"]),
        SeedEntry(latin: "hardware", devaSeeds: ["हार्डवेयर", "हार्डवेर"]),
        SeedEntry(latin: "browser", devaSeeds: ["ब्राउजर", "ब्राऊजर"]),
        SeedEntry(latin: "app", devaSeeds: ["एप", "एप्प", "ऐप"]),
        SeedEntry(latin: "website", devaSeeds: ["वेबसाइट", "वेबसाईट", "वेभसाइट"]),
        SeedEntry(latin: "link", devaSeeds: ["लिंक", "लिङ्क", "लींक"]),
        SeedEntry(latin: "screenshot", devaSeeds: ["स्क्रिनसट", "स्क्रीनसट", "स्क्रिनशट", "स्क्रीनशट"]),
        SeedEntry(latin: "photo", devaSeeds: ["फोटो"]),
        SeedEntry(latin: "video", devaSeeds: ["भिडियो", "भिडिओ", "विडियो"]),
        SeedEntry(latin: "PDF", devaSeeds: ["पीडीएफ", "पिडिएफ", "पिडीएफ"]),
        SeedEntry(latin: "keyboard", devaSeeds: ["किबोर्ड", "कीबोर्ड"]),
        SeedEntry(latin: "laptop", devaSeeds: ["ल्यापटप", "लैपटप"]),
        SeedEntry(latin: "computer", devaSeeds: ["कम्प्युटर", "कंप्युटर"]),
        SeedEntry(latin: "mobile", devaSeeds: ["मोबाइल", "मोबाईल"]),
        SeedEntry(latin: "online", devaSeeds: ["अनलाइन", "अनलाईन", "ओनलाइन"]),
        SeedEntry(latin: "offline", devaSeeds: ["अफलाइन", "अफ्लाईन", "अफलाईन"]),
        SeedEntry(latin: "homework", devaSeeds: ["होमवर्क", "होम्वर्क"]),
        SeedEntry(latin: "exam", devaSeeds: ["एक्जाम", "इक्जाम"]),
        SeedEntry(latin: "office", devaSeeds: ["अफिस", "ओफिस"]),
        SeedEntry(latin: "deadline", devaSeeds: ["डेडलाइन", "डेडलाईन"]),
        SeedEntry(latin: "payment", devaSeeds: ["पेमेन्ट", "पेमेंट"]),
        SeedEntry(latin: "location", devaSeeds: ["लोकेसन", "लोकेशन"]),
        SeedEntry(latin: "English", devaSeeds: ["इंग्लिस", "इङ्लिस", "इङ्ग्लिस", "इङ्ग्लिश", "इंग्लिश"]),
        SeedEntry(latin: "Nepanglish", devaSeeds: ["नेपाङ्लिस", "नेपांग्लिस", "नेपाङ्ग्लिस", "नेपाङ्लिश"]),
    ]

    private static let edgePunctuation: Set<Character> = [
        "।", "॥", ",", ".", "?", "!", ";", ":", "\"", "'",
        "(", ")", "[", "]", "—", "-", "“", "”", "‘", "’",
    ]

    private static func tokenizePreservingWhitespace(_ text: String) -> [RawToken] {
        var result: [RawToken] = []
        let chars = Array(text)
        var i = 0
        while i < chars.count {
            let isWs = chars[i].isWhitespace
            let start = i
            i += 1
            while i < chars.count && chars[i].isWhitespace == isWs {
                i += 1
            }
            result.append(RawToken(raw: String(chars[start..<i]), isWhitespace: isWs))
        }
        return result
    }

    private static func splitEdgePunctuation(_ token: String) -> PunctSplit {
        let chars = Array(token)
        var start = 0
        var end = chars.count
        while start < end && edgePunctuation.contains(chars[start]) { start += 1 }
        while end > start && edgePunctuation.contains(chars[end - 1]) { end -= 1 }
        return PunctSplit(
            leading: String(chars[0..<start]),
            core: String(chars[start..<end]),
            trailing: String(chars[end..<chars.count])
        )
    }

    private static func containsDevanagari(_ text: String) -> Bool {
        for scalar in text.unicodeScalars {
            if scalar.value >= 0x0900 && scalar.value <= 0x097F {
                return true
            }
        }
        return false
    }

    private static func isPlainAsciiWord(_ text: String) -> Bool {
        for scalar in text.unicodeScalars {
            let isLower = scalar.value >= 97 && scalar.value <= 122
            let isUpper = scalar.value >= 65 && scalar.value <= 90
            if !isLower && !isUpper {
                return false
            }
        }
        return !text.isEmpty
    }
}
