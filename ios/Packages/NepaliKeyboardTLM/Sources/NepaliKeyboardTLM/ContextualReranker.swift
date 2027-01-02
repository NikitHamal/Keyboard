import Foundation

/// Optional skeleton-bigram LM interface (for CompactLM / BiGramModel interoperability).
public protocol BigramScoreSource: Sendable {
    func lp(prev: String?, curr: String, alpha: Double) -> Double
    func bigramsFor(prevSkel: String) -> [(String, Double)]
}

/// Fast IME-time Nepali contextual homograph/homophone reranker, CTX1 zero-copy binary table,
/// 1-word retrospective disambiguator, and top-3 spacebar next-word predictor.
///
/// Mirrored 1:1 with `transliteration` (`context_rerank.rs` / `docs/tlm.js`) and Android `ContextualReranker.kt`.
public enum ContextualReranker {
    public static let ctx1Version: UInt16 = 1

    private static let nasalFollow: Set<Unicode.Scalar> = Set("कखगघचछजझटठडढतथदधपफबभ".unicodeScalars)

    private static let nextWordBlockJoin: Set<String> = [
        "ले", "लाई", "मा", "बाट", "देखि", "सम्म", "सँग", "सँगै", "भन्दा",
        "हरू", "हरु", "का", "की", "को", "हरूलाई", "हरूमा", "हरूको", "हरूले",
        "हरूका", "हरूबाट", "हरूसँग", "प्रति", "तिर", "मै",
    ]

    private static let validSingleCharWords: Set<String> = ["म", "र", "त", "छ", "ऊ", "न"]

    public static let defaultStarters: [String] = ["म", "यो", "आज", "तपाईं", "हामी", "नेपाल", "के", "अहिले"]
    public static let defaultFallbackNext: [String] = ["पनि", "छ", "र", "हो", "नै", "त", "यो", "छैन"]

    private static let janaModalNext: Set<String> = [
        "पर्छ", "पर्दैन", "पर्‍यो", "पर्यो", "पर्ने", "परेको", "पर्ला", "पर्थ्यो",
        "पाइँदैन", "पाइदैन", "पाइन्छ", "पाइँछ",
        "थाल्यो", "थाले", "थालेको", "थालेका", "थालिन्", "थाल्छ", "थाल्छु",
        "सकिन्छ", "सकिँदैन", "सक्छ", "सक्छु", "सक्ने", "सक्दिन", "सक्दैन", "सकेन", "सकिएन", "सक्ला", "सक्थ्यो",
        "हुँदैन", "हुदैन", "हुन्छ", "हुने",
        "मन", "लाग्यो", "लाग्छ", "लागेको", "लागेका", "लाग्दैन",
        "खोजेको", "खोजेँ", "खोजे", "खोज्दै", "खोज्छ", "खोज्छु",
        "चाहन्छु", "चाहन्छ", "चाहन्छन्", "चाहेको", "चाहन्थेँ",
        "मिल्छ", "मिल्दैन", "तयार",
        "दिनुहोस्", "दिनुस्", "देऊ", "नदिनु", "दिन्छु", "दिएँ", "दिएन",
        "भनेको", "भन्यो", "भनेर", "आटेको", "आँटेको", "लागेकी",
    ]

    private static let quantifierWords: Set<String> = [
        "एक", "दुई", "दुइ", "तीन", "तिन", "चार", "पाँच", "पाच", "छ", "सात", "आठ", "नौ",
        "दस", "दश", "एघार", "बाह्र", "तेह्र", "चौध", "पन्ध्र", "सोह्र", "सत्र", "अठार", "उन्नाइस",
        "बीस", "बिस", "तीस", "तिस", "चालीस", "चालिस", "पचास", "साठी", "सत्तरी", "असी", "नब्बे",
        "सय", "हजार", "लाख", "करोड", "दर्जन",
        "कति", "धेरै", "थोरै", "केही", "केहि", "सबै", "प्रत्येक", "जम्मा", "अरू", "अरु", "अर्को",
        "दुवै", "तिनै", "चारै", "पाँचै", "कयौँ", "कयौं", "अनेक", "सयौँ", "हजारौँ", "कतिपय", "दुइटा",
    ]

    private static let janaVerbFrameLeft: Set<String> = [
        "घर", "एयरपोर्ट", "अफिस", "कार्यालय", "स्कुल", "विद्यालय", "कलेज", "बजार", "अस्पताल",
        "काठमाडौँ", "काठमाडौं", "पोखरा", "ललितपुर", "भक्तपुर", "विदेश", "नेपाल", "भारत", "अमेरिका",
        "त्यहाँ", "यहाँ", "कहाँ", "उता", "यता", "बाहिर", "भित्र", "माथि", "तल", "टाढा", "नजिक",
        "गाउँ", "सहर", "मन्दिर", "होटल", "रेस्टुरेन्ट", "सिनेमा", "पार्क", "बैंक", "थाना", "स्टेशन",
        "भोलि", "आज", "अहिले", "छिट्टै", "सँगै", "एक्लै", "फेरि", "चाँडै", "बिहान", "बेलुका",
        "मलाई", "हामीलाई", "तिमीलाई", "तपाईंलाई", "उसलाई", "उनलाई", "घुम्न", "भेट्न", "पढ्न", "काम",
    ]

    private static let verbFrameSuffixes: [String] = [
        "तिर", "मा", "बाट", "सम्म", "तर्फ", "अगाडि", "पछाडि", "भित्र", "बाहिर",
    ]

    private static let paniLeftTriggers: Set<String> = [
        "चिसो", "तातो", "पिउने", "खाने", "शुद्ध", "वर्षा", "बर्सा", "सफा", "फोहोर",
        "गिलास", "बोतल", "धारा", "धारामा", "इनार", "नदी", "खोला", "कुवा", "ट्याङ्की",
        "मनतातो", "उमालेको", "फिल्टर", "मिनरल", "नुहाउने", "झरी", "बर्सात", "खोलाको",
        "नदीको", "धाराको", "इनारको", "वर्षाको", "हल्का", "मीठो", "मिठो", "नुनिलो", "गहिरो",
        "बरफ", "हिउँ", "बर्षा",
    ]

    private static let paniRightTriggers: Set<String> = [
        "पर्‍यो", "पर्यो", "पर्छ", "पर्दै", "परिरहेको", "परेन", "पर्दैन", "पर्ने", "परेको",
        "पिउनु", "पिउन", "पिउँछु", "पिएँ", "पिउँदै", "पिएर", "पिउँछ",
        "ल्याउनु", "ल्याऊ", "ल्याइदिनुहोस्", "ल्याइदिनुस्", "ल्याइदेऊ",
        "दिनुहोस्", "दिनुस्", "चाहियो", "चाहिएको", "बग्यो", "बग्छ", "बग्दै",
        "भर्नु", "भरेँ", "सकियो", "चिसो", "तातो", "उमाल्नु", "तताउनु", "खन्याउनु", "छर्कनु",
    ]

    private static let paniGeneralSubj: Set<String> = ["म", "तिमी", "हामी", "तपाईं", "ऊ", "उनी", "यो", "त्यो", "उनीहरू", "तिनीहरू"]
    private static let deenContext: Set<String> = ["दुःखी", "दुखी", "दुःख", "हीन", "असहाय", "गरीब", "गरिब", "दयाल", "बन्धु", "नाथ", "दरिद्र"]
    private static let eggLeft: Set<String> = ["कुखुराको", "हाँसको", "उसिनेको", "उसिनेर", "तारेको", "काँचो", "अण्डा", "कुखुरा", "हाँस"]
    private static let eggRight: Set<String> = ["पार्नु", "पार्छ", "पार्‍यो", "पारेको", "पार्दै", "उसिन", "उसिन्नु", "तार्नु", "फुट्यो"]
    private static let flowerContext: Set<String> = [
        "रातो", "पहेँलो", "पहेलो", "सेतो", "नीलो", "गुलाबी", "गुलाबको", "सयपत्री", "मखमली",
        "कमलको", "बगैँचाको", "बगैंचाको", "सुन्दर", "सुगन्धित", "ताजा", "फुल्छ", "फुल्यो",
        "फुलेको", "फुल्दै", "चढाउनु", "माला", "बगैँचा", "बगैंचा", "पुजा", "पूजा", "थुँगा",
    ]
    private static let moonContext: Set<String> = [
        "आकाशमा", "आकाशको", "आकाश", "रातको", "राति", "पूर्णिमाको", "पूर्णिमा", "चम्किलो",
        "तारा", "उदायो", "उदाउँछ", "उदाएको", "किरण", "उज्यालो", "चाँदनी", "गगनमा",
    ]
    private static let puraCompleteLeft: Set<String> = [
        "काम", "सपना", "इच्छा", "आशा", "लक्ष्य", "योजना", "वाचा", "कोर्स", "पाठ", "अध्ययन",
        "तयारी", "प्रक्रिया", "जिम्मेवारी", "कर्तव्य", "अवधि", "समय", "जीवन",
    ]
    private static let puraCompleteRight: Set<String> = [
        "भयो", "भएन", "गर्नु", "गर्छु", "गरेँ", "गर्‍यो", "गर्यो", "हुन्छ", "हुनेछ", "गरेको",
        "गर्न", "गर्दै", "पार्नु", "पारेँ", "दिन", "रात", "वर्ष", "महिना", "हप्ता", "समय", "जीवन",
    ]
    private static let arrowBankContext: Set<String> = [
        "धनुष", "धनु", "बाण", "कमान", "नदीको", "नदी", "खोलाको", "खोला", "समुद्रको", "गङ्गाको", "बागमतीको",
        "हान्नु", "हान्यो", "हान्दै", "चलाउनु", "चलायो", "लाग्यो", "निशाना",
    ]
    private static let kiFemNext: Set<String> = [
        "आमा", "दिदी", "बहिनी", "छोरी", "श्रीमती", "पत्नी", "बुहारी", "भाउजू", "भाउजु",
        "काकी", "माइजू", "माइजु", "फुपू", "फुपु", "सानीमा", "ठूलीआमा", "ठुलीआमा", "हजुरआमा",
        "नातिनी", "भतिजी", "भान्जी", "साली", "सासू", "सासु", "नन्द", "प्रेमिका", "केटी",
        "महिला", "नारी", "युवती", "बालिका", "रानी", "राजकुमारी", "देवी", "शिक्षिका", "छात्रा",
        "राम्री", "नराम्री", "सुन्दरी", "प्यारी", "सानी", "ठूली", "ठुली", "काली", "गोरी",
        "जेठी", "माइली", "साइली", "कान्छी", "एक्ली", "थिइन्", "छिन्", "भइन्", "गएकी", "आएकी",
    ]
    private static let kiNonPossPrev: Set<String> = [
        "", "हो", "होइन", "छ", "छैन", "थियो", "भन्यो", "भनेँ", "भन्छन्", "सोध्यो", "थाहा",
        "र", "तर", "अनि", "पनि", "त", "कि", "वा", "अथवा",
    ]
    private static let khanExtraNext: Set<String> = [
        "जान्छु", "गएँ", "गयौँ", "गयो", "गएको", "आएँ", "आऊ", "आयो", "आउनुहोस्", "बसेँ", "बस्यो",
    ]
    private static let khanaNounLeft: Set<String> = [
        "मिठो", "मीठो", "तातो", "चिसो", "बिहानको", "बेलुकाको", "दिउँसोको", "नेपाली", "घरको", "होटलको", "रातिको",
    ]
    private static let khanaNounRight: Set<String> = [
        "खायो", "खाएँ", "खान्छु", "खाँदै", "खाएर", "खानुहोस्", "खानु", "खान",
        "पकाउनु", "पकाएँ", "पकाउँदै", "पकायो", "पकाउने", "बनाउनु", "तयार", "पाक्यो", "मिठो", "मीठो",
    ]
    private static let basnaAromaLeft: Set<String> = [
        "मिठो", "मीठो", "राम्रो", "नमिठो", "सुगन्धित", "फूलको", "अत्तरको", "चियाको", "खानाको", "धूपको", "कफीको", "माटोको",
    ]
    private static let basnaAromaRight: Set<String> = ["आयो", "आउँछ", "आइरहेको", "आउँदै", "चल्छ", "चल्यो", "फैलियो"]
    private static let subj1s: Set<String> = ["म", "मैले"]
    private static let subj2: Set<String> = ["तिमी", "तिमीले"]
    private static let subj1p: Set<String> = ["हामी", "हामीले", "हामीहरू", "हामीहरूले"]
    private static let subj3p: Set<String> = [
        "उनीहरू", "तिनीहरू", "तपाईंहरू", "सबै", "मानिसहरू", "विद्यार्थीहरू", "बच्चाहरू", "नेताहरू", "साथीहरू", "उनी", "उहाँ",
    ]
    private static let kamLessLeft: Set<String> = [
        "पैसा", "बजेट", "समय", "मूल्य", "दाम", "भार", "तौल", "उमेर", "तापक्रम", "संख्या",
        "खर्च", "दूरी", "लम्बाइ", "उचाइ", "शक्ति", "क्षमता", "सम्भावना", "अलि", "एकदम", "धेरै",
    ]
    private static let kamLessRight: Set<String> = [
        "पर्‍यो", "पर्यो", "पर्छ", "भयो", "हुन्छ", "छ", "छैन", "गर्नु", "गर्न", "गरेको", "हुँदै", "मात्र", "मात्रा",
    ]
    private static let kaamWorkLeft: Set<String> = [
        "मेरो", "तिम्रो", "हाम्रो", "तपाईंको", "उसको", "उनको", "अफिसको", "घरको", "नयाँ", "ठूलो", "जरुरी", "सरकारी",
    ]
    private static let kaamWorkRight: Set<String> = [
        "सकियो", "बाँकी", "बाकी", "गर्न", "गर्नु", "गर्छु", "गरेँ", "गरे", "गर्दै", "छ", "पाएँ", "खोज्दै",
    ]
    private static let past3pPluralPairs: [(String, String)] = [
        ("आए", "आएँ"),
        ("गए", "गएँ"),
        ("खाए", "खाएँ"),
        ("भए", "भएँ"),
        ("बसे", "बसेँ"),
    ]
    private static let kataWhereRight: Set<String> = [
        "जान", "जाने", "गए", "गयो", "गयौ", "गयौं", "गयौँ", "गएँ", "गएको", "गएकी",
        "जान्छु", "जान्छौ", "जान्छ", "जाँदै", "हिँडेको", "हिँड्यौ", "पुग्यौ", "पुग्यो",
        "तिर", "बाट", "पट्टि", "आएको",
    ]
    private static let kathaStoryCtx: Set<String> = [
        "सुनाउ", "सुनाऊ", "सुनाउनु", "पढ्न", "पढेँ", "पढ्यो", "लेख्न", "लेख्यो",
        "राम्रो", "रोचक", "लामो", "छोटो", "लोक", "पुस्तक", "किताब", "भन", "भन्नु",
    ]
    private static let copulaSet: Set<String> = ["छ", "छु", "छन्", "छौ", "छौँ", "छौं"]

    public static func lmSkel(_ s: String) -> String {
        var tmp = String.UnicodeScalarView()
        tmp.reserveCapacity(s.unicodeScalars.count)
        for c in s.unicodeScalars {
            switch c {
            case "\u{200d}", "\u{200c}":
                continue
            case "ी":
                tmp.append("ि")
            case "ू":
                tmp.append("ु")
            case "ई":
                tmp.append("इ")
            case "ऊ":
                tmp.append("उ")
            case "ँ":
                tmp.append("ं")
            case "श", "ष":
                tmp.append("स")
            case "ण":
                tmp.append("न")
            case "व":
                tmp.append("ब")
            case "ृ":
                tmp.append("र")
                tmp.append("ि")
            default:
                tmp.append(c)
            }
        }
        let replaced = String(tmp)
            .replacingOccurrences(of: "ङ्", with: "ं")
            .replacingOccurrences(of: "ञ्", with: "ं")
        let scalars = Array(replaced.unicodeScalars)
        var out = String.UnicodeScalarView()
        out.reserveCapacity(scalars.count)
        for i in 0..<scalars.count {
            if scalars[i] == "ं", i + 1 < scalars.count, nasalFollow.contains(scalars[i + 1]) {
                out.append("न")
            } else {
                out.append(scalars[i])
            }
        }
        while out.last == "्" {
            out.removeLast()
        }
        return String(out)
    }

    public static func academyNorm(_ w: String) -> String {
        switch w {
        case "छन": return "छन्"
        case "हुन": return "हुन्"
        case "छैनन": return "छैनन्"
        case "थिएनन": return "थिएनन्"
        case "गर्छन": return "गर्छन्"
        case "जान्छन": return "जान्छन्"
        case "आउँछन": return "आउँछन्"
        case "सक्छन": return "सक्छन्"
        case "पर्छन": return "पर्छन्"
        case "हुन्छन": return "हुन्छन्"
        case "बस्छन": return "बस्छन्"
        case "खान्छन": return "खान्छन्"
        case "हेर्नुहोस": return "हेर्नुहोस्"
        case "आउनुहोस": return "आउनुहोस्"
        case "गर्नुहोस": return "गर्नुहोस्"
        case "दिनुहोस": return "दिनुहोस्"
        case "बस्नुहोस": return "बस्नुहोस्"
        case "लिनुहोस": return "लिनुहोस्"
        case "भन्नुहोस": return "भन्नुहोस्"
        case "जानुहोस": return "जानुहोस्"
        case "तपाई": return "तपाईं"
        default: return w
        }
    }

    private static func romanLookaheadToDev(_ tokLower: String) -> String {
        switch tokLower {
        case "parxa", "parchha", "parcha": return "पर्छ"
        case "pardaina": return "पर्दैन"
        case "paryo": return "पर्‍यो"
        case "parne": return "पर्ने"
        case "pareko": return "परेको"
        case "parla": return "पर्ला"
        case "paidaina", "paaidaina": return "पाइँदैन"
        case "painxa", "painchha": return "पाइन्छ"
        case "thalyo": return "थाल्यो"
        case "thale": return "थाले"
        case "thaleko": return "थालेको"
        case "thalin": return "थालिन्"
        case "sakinxa", "sakinchha", "sakincha": return "सकिन्छ"
        case "sakxa", "sakchha", "sakcha": return "सक्छ"
        case "sakne": return "सक्ने"
        case "sakdina": return "सक्दिन"
        case "sakena": return "सकेन"
        case "sakiena": return "सकिएन"
        case "sakla": return "सक्ला"
        case "hudaina", "hundaina": return "हुँदैन"
        case "hunxa", "hunchha", "huncha": return "हुन्छ"
        case "man", "mann": return "मन"
        case "lagyo": return "लाग्यो"
        case "lagxa", "lagchha": return "लाग्छ"
        case "lageko": return "लागेको"
        case "lageka": return "लागेका"
        case "khojeko": return "खोजेको"
        case "khoje": return "खोजेँ"
        case "khojdai": return "खोज्दै"
        case "chahanxu", "chahanchhu": return "चाहन्छु"
        case "chahanxa", "chahanchha": return "चाहन्छ"
        case "milxa", "milchha": return "मिल्छ"
        case "mildaina": return "मिल्दैन"
        case "dinuhos": return "दिनुहोस्"
        case "dinus": return "दिनुस्"
        case "deu": return "देऊ"
        case "nadinu": return "नदिनु"
        case "tayar", "tayaar": return "तयार"
        case "pardai": return "पर्दै"
        case "pariraheko": return "परिरहेको"
        case "parena": return "परेन"
        case "piunu": return "पिउनु"
        case "piun": return "पिउन"
        case "piuxu", "piuchhu": return "पिउँछु"
        case "piye": return "पिएँ"
        case "lyaunu": return "ल्याउनु"
        case "lyau": return "ल्याऊ"
        case "chahiyo": return "चाहियो"
        case "chahiyeko": return "चाहिएको"
        case "bagyo": return "बग्यो"
        case "bharnu": return "भर्नु"
        case "sakiyo": return "सकियो"
        case "khayo": return "खायो"
        case "khaye": return "खाएँ"
        case "khanxu", "khanchhu": return "खान्छु"
        case "pakaunu": return "पकाउनु"
        case "pakaye": return "पकाएँ"
        case "janxu", "janchhu", "jaanchhu": return "जान्छु"
        case "gaye": return "गएँ"
        case "gayau": return "गयौँ"
        case "gayo": return "गयो"
        case "aaye": return "आएँ"
        case "aau": return "आऊ"
        case "aayo": return "आयो"
        case "auxa", "aauchha": return "आउँछ"
        case "aairaheko": return "आइरहेको"
        case "dukhi": return "दुःखी"
        case "hin", "heen": return "हीन"
        case "fulyo", "phulyo": return "फुल्यो"
        case "fulxa", "phulchha": return "फुल्छ"
        case "mala": return "माला"
        case "parnu": return "पार्नु"
        case "parxa_egg": return "पार्छ"
        case "tara": return "तारा"
        case "udayo": return "उदायो"
        case "udauxa": return "उदाउँछ"
        case "kiran": return "किरण"
        case "ujyalo": return "उज्यालो"
        case "bhayo": return "भयो"
        case "garnu": return "गर्नु"
        case "garxu", "garchhu": return "गर्छु"
        case "garyo": return "गर्‍यो"
        case "gareko": return "गरेको"
        case "hanyo": return "हान्यो"
        case "hannu": return "हान्नु"
        case "chalaunu": return "चलाउनु"
        case "aama", "ama": return "आमा"
        case "didi": return "दिदी"
        case "bahini": return "बहिनी"
        case "chhori", "xori": return "छोरी"
        case "shrimati": return "श्रीमती"
        case "keti": return "केटी"
        case "ramri": return "राम्री"
        case "sani": return "सानी"
        case "chhin": return "छिन्"
        case "thiin": return "थिइन्"
        default: return ""
        }
    }

    internal static func curatedTrigrams(_ sk2: String, _ sk1: String) -> [(String, Double)] {
        switch (sk2, sk1) {
        case ("म", "घर"): return [("जान्छु", 12.0), ("गएँ", 10.0), ("आएँ", 8.0)]
        case ("म", "पनि"): return [("जान्छु", 12.0), ("आउँछु", 10.0), ("गर्छु", 8.0)]
        case ("म", "आज"): return [("घर", 11.0), ("अफिस", 9.0), ("बजार", 8.0)]
        case ("म", "भोलि"): return [("जान्छु", 11.0), ("आउँछु", 9.5), ("बिहान", 8.5)]
        case ("मलाइ", "चिसो"): return [("पानी", 13.0), ("लाग्यो", 10.0), ("छ", 7.0)]
        case ("मलाइ", "तातो"): return [("पानी", 13.0), ("चिया", 10.5), ("खाना", 8.0)]
        case ("तपाइं", "कस्तो"): return [("हुनुहुन्छ", 14.0), ("छ", 8.0), ("लाग्यो", 6.0)]
        case ("तपाइं", "कहां"): return [("हुनुहुन्छ", 13.0), ("जानुहुन्छ", 10.5), ("बस्नुहुन्छ", 8.5)]
        case ("तिमि", "कहां"): return [("छौ", 13.0), ("जान्छौ", 10.5), ("गयौ", 8.5)]
        case ("तिमि", "कस्तो"): return [("छौ", 14.0), ("लाग्यो", 8.0), ("छ", 6.0)]
        case ("हामि", "भोलि"): return [("जान्छौँ", 12.0), ("भेटौँला", 10.0), ("बिहान", 8.5)]
        case ("हामि", "घर"): return [("जान्छौँ", 12.0), ("गयौँ", 10.0), ("आउँछौँ", 8.0)]
        case ("भोलि", "एयरपोर्ट"): return [("जान", 13.0), ("पुग्न", 9.5), ("जाने", 8.0)]
        case ("एयरपोर्ट", "जान"): return [("पर्छ", 13.0), ("लागेको", 10.0), ("सक्छ", 8.0)]
        case ("घर", "जान"): return [("पर्छ", 12.5), ("मन", 11.0), ("लाग्यो", 9.0)]
        case ("चिसो", "पानि"): return [("पिउन", 12.0), ("खान", 10.0), ("छ", 8.5)]
        case ("तातो", "पानि"): return [("पिउन", 12.0), ("खान", 10.0), ("छ", 8.5)]
        case ("दुइ", "जना"): return [("मान्छे", 12.0), ("साथी", 10.5), ("आए", 9.0)]
        case ("एक", "जना"): return [("मान्छे", 12.0), ("साथी", 10.5), ("व्यक्ति", 9.0)]
        case ("सबै", "जना"): return [("आए", 11.5), ("मिलेर", 10.5), ("खुसी", 8.5)]
        case ("खाना", "खान"): return [("मन", 12.0), ("जान्छु", 10.0), ("पर्छ", 9.0)]
        case ("काम", "गर्न"): return [("पर्छ", 13.0), ("सकिन्छ", 10.5), ("मन", 9.0)]
        case ("काम", "पुरा"): return [("भयो", 13.0), ("गर्न", 10.5), ("गरेँ", 9.0)]
        case ("के", "गर्दै"): return [("हुनुहुन्छ", 13.0), ("छौ", 11.0), ("छ", 9.0)]
        case ("के", "खबर"): return [("छ", 14.0), ("हो", 9.0), ("सुनाउनुहोस्", 7.5)]
        case ("कस्तो", "राम्रो"): return [("छ", 13.0), ("दिन", 10.5), ("लाग्यो", 9.0)]
        case ("आज", "पानि"): return [("पर्छ", 12.5), ("पर्‍यो", 11.0), ("पर्दै", 9.5)]
        case ("आकासमा", "जुन"): return [("उदायो", 12.0), ("तारा", 10.5), ("लाग्यो", 9.0)]
        case ("मेरो", "नाम"): return [("हो", 11.0), ("र", 8.0), ("पनि", 7.0)]
        case ("धन्यबाद", "तपाइंलाइ"): return [("धेरै", 11.0), ("पनि", 9.5), ("हजुर", 8.0)]
        default: return []
        }
    }

    internal static func curatedBigrams(_ sk1: String) -> [(String, Double)] {
        switch sk1 {
        case "चिसो": return [("पानी", 9.5), ("मौसम", 8.5), ("हावा", 7.5)]
        case "तातो": return [("पानी", 10.0), ("चिया", 9.0), ("खाना", 8.0)]
        case "पिउने": return [("पानी", 11.0), ("गिलास", 7.0), ("चिया", 6.5)]
        case "सुद्ध": return [("पानी", 10.0), ("हावा", 8.0), ("नेपाली", 7.0)]
        case "दुइ": return [("जना", 10.0), ("सय", 8.5), ("हजार", 8.0)]
        case "एक": return [("जना", 9.5), ("दिन", 9.0), ("पटक", 8.5)]
        case "तिन": return [("जना", 9.5), ("दिन", 8.5), ("वटा", 8.0)]
        case "कति": return [("जना", 9.5), ("बजे", 9.0), ("पर्छ", 8.5)]
        case "जान": return [("पर्छ", 10.0), ("लागेको", 9.0), ("सक्छ", 8.5)]
        case "गर्न": return [("पर्छ", 10.0), ("सकिन्छ", 9.0), ("सक्छ", 8.5)]
        case "खान": return [("मन", 9.5), ("पर्छ", 9.0), ("जान्छु", 8.0)]
        case "बस्न": return [("पर्छ", 9.5), ("सकिन्छ", 9.0), ("मन", 8.5)]
        case "नमस्ते": return [("कस्तो", 9.5), ("सञ्चै", 9.0), ("हजुर", 8.0)]
        case "कस्तो": return [("छ", 10.0), ("हुनुहुन्छ", 9.5), ("राम्रो", 8.5)]
        case "के": return [("छ", 10.0), ("हो", 9.5), ("भयो", 8.5)]
        case "तपाइं": return [("कस्तो", 9.5), ("पनि", 8.5), ("आफ्नो", 8.0)]
        case "भोलि": return [("बिहान", 9.5), ("नै", 8.5), ("भेटौँला", 8.0)]
        case "रातो": return [("फूल", 9.5), ("रङ", 8.0), ("टीका", 7.5)]
        case "आकासमा": return [("जून", 9.5), ("तारा", 9.0), ("बादल", 8.5)]
        default: return []
        }
    }

    public static func isValidNextWord(_ w: String) -> Bool {
        if w.isEmpty || nextWordBlockJoin.contains(w) { return false }
        var scalarCount = 0
        for sc in w.unicodeScalars {
            scalarCount += 1
            let v = sc.value
            let ok = (v >= 0x0900 && v <= 0x0963)
                || (v >= 0x0971 && v <= 0x097F)
                || v == 0x200C
                || v == 0x200D
            if !ok { return false }
        }
        if scalarCount == 1 && !validSingleCharWords.contains(w) { return false }
        if w.unicodeScalars.last == "्" && scalarCount <= 2 { return false }
        return true
    }

    private static func isQuantifier(_ tok: String) -> Bool {
        if tok.isEmpty { return false }
        if quantifierWords.contains(tok) { return true }
        for sc in tok.unicodeScalars {
            let v = sc.value
            if (v >= 0x30 && v <= 0x39) || (v >= 0x0966 && v <= 0x096F) { return true }
        }
        return tok.unicodeScalars.count >= 4 && (tok.hasSuffix("वटा") || tok.hasSuffix("ओटा") || tok.hasSuffix("टा"))
    }

    private static func isVerbFrameLeft(_ prev1: String, _ left: [String]) -> Bool {
        if prev1.isEmpty { return false }
        if janaVerbFrameLeft.contains(prev1) { return true }
        if prev1.unicodeScalars.count >= 3 && verbFrameSuffixes.contains(where: { prev1.hasSuffix($0) }) {
            return true
        }
        return left.contains { janaVerbFrameLeft.contains($0) }
    }

    private static func resolveRightContext(_ rightContext: String?) -> String {
        guard let raw = rightContext?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return ""
        }
        let tok = raw.split(whereSeparator: { $0.isWhitespace }).first.map(String.init) ?? ""
        if tok.unicodeScalars.allSatisfy({ $0.value <= 0x7F }) {
            return romanLookaheadToDev(tok.lowercased())
        }
        return tok
    }

    internal static func ruleDelta(
        cand: String,
        candSet: Set<String>,
        prev1: String,
        left: [String],
        nxt: String
    ) -> Double {
        var delta = 0.0
        let leftHasQuant = isQuantifier(prev1)
        let leftVerbFrame = isVerbFrameLeft(prev1, left)
        let last2 = left.suffix(2)
        let last3 = left.suffix(3)

        if cand == "जान" || cand == "जना" {
            if leftHasQuant {
                delta += (cand == "जना") ? 4.5 : -2.5
            } else if janaModalNext.contains(nxt) {
                delta += (cand == "जान") ? 4.5 : -3.0
            } else if leftVerbFrame {
                delta += (cand == "जान") ? 3.0 : -2.0
            }
        }
        if cand == "पानी" || cand == "पनि" {
            let waterLeft = paniLeftTriggers.contains(prev1) || last2.contains { paniLeftTriggers.contains($0) }
            let waterRight = paniRightTriggers.contains(nxt)
            if waterLeft || waterRight {
                delta += (cand == "पानी") ? 4.5 : -2.0
            } else if paniGeneralSubj.contains(prev1) {
                delta += (cand == "पनि") ? 1.8 : -0.5
            }
        }
        if (cand == "दिन" || cand == "दीन") &&
            (deenContext.contains(prev1) || deenContext.contains(nxt) || last2.contains { deenContext.contains($0) }) {
            delta += (cand == "दीन") ? 12.0 : -2.0
        }
        if cand == "फुल" || cand == "फूल" {
            let eggCtx = eggLeft.contains(prev1) || eggRight.contains(nxt) || last2.contains { eggLeft.contains($0) }
            let flowerCtx = flowerContext.contains(prev1) || flowerContext.contains(nxt) || last2.contains { flowerContext.contains($0) }
            if eggCtx && !flowerCtx {
                delta += (cand == "फुल") ? 4.0 : -2.0
            } else if flowerCtx && !eggCtx {
                delta += (cand == "फूल") ? 4.0 : -2.0
            }
        }
        if (cand == "जुन" || cand == "जून") &&
            (moonContext.contains(prev1) || moonContext.contains(nxt) || last2.contains { moonContext.contains($0) }) {
            delta += (cand == "जून") ? 6.5 : -2.0
        }
        if (cand == "पूरा" || cand == "पुरा") &&
            (puraCompleteLeft.contains(prev1) || puraCompleteRight.contains(nxt) || last2.contains { puraCompleteLeft.contains($0) }) {
            delta += (cand == "पूरा") ? 3.5 : -1.5
        }
        if (cand == "तिर" || cand == "तीर") &&
            (arrowBankContext.contains(prev1) || arrowBankContext.contains(nxt) || last3.contains { arrowBankContext.contains($0) }) {
            delta += (cand == "तीर") ? 5.0 : -2.0
        }
        if cand == "कि" || cand == "की" {
            if kiFemNext.contains(nxt) && !prev1.isEmpty && !kiNonPossPrev.contains(prev1) {
                delta += (cand == "की") ? 4.5 : -2.0
            } else if !nxt.isEmpty && !kiFemNext.contains(nxt) && kiNonPossPrev.contains(prev1) && cand == "कि" {
                delta += 1.5
            }
        }
        if cand == "गर्न" || cand == "गर्ना" {
            if cand == "गर्न" && (janaModalNext.contains(nxt) || !prev1.isEmpty) {
                delta += 2.0
            } else if cand == "गर्ना" {
                delta -= 3.5
            }
        }
        if cand == "खान" || cand == "खाना" || cand == "खना" {
            if cand == "खना" {
                delta -= 4.5
            } else if janaModalNext.contains(nxt) || khanExtraNext.contains(nxt) {
                delta += (cand == "खान") ? 7.5 : -2.0
            } else if (khanaNounLeft.contains(prev1) || khanaNounRight.contains(nxt)) && cand == "खाना" {
                delta += 3.0
            }
        }
        if cand == "बस्न" || cand == "बास्ना" || cand == "बासना" || cand == "वासना" {
            let aromaCtx = basnaAromaLeft.contains(prev1) || basnaAromaRight.contains(nxt) || last2.contains { basnaAromaLeft.contains($0) }
            if aromaCtx {
                switch cand {
                case "बास्ना": delta += 5.0
                case "बासना": delta += 3.5
                default: delta -= 2.0
                }
            } else if janaModalNext.contains(nxt) {
                delta += (cand == "बस्न") ? 3.0 : -1.5
            }
        }
        if (cand == "कता" || cand == "कथा") && candSet.contains("कता") && candSet.contains("कथा") {
            let whereRight = kataWhereRight.contains(nxt)
            let storyCtx = kathaStoryCtx.contains(prev1) || kathaStoryCtx.contains(nxt) || last2.contains { kathaStoryCtx.contains($0) }
            if whereRight && !storyCtx {
                delta += (cand == "कता") ? 4.5 : -2.0
            } else if storyCtx && !whereRight {
                delta += (cand == "कथा") ? 3.5 : -1.5
            }
        }
        if cand == "कम" || cand == "काम" {
            let lessLeft = kamLessLeft.contains(prev1) || last2.contains { kamLessLeft.contains($0) }
            let lessRight = kamLessRight.contains(nxt)
            let workLeft = kaamWorkLeft.contains(prev1) || last2.contains { kaamWorkLeft.contains($0) }
            let workRight = kaamWorkRight.contains(nxt)
            if lessLeft && lessRight && !workLeft && !workRight {
                delta += (cand == "कम") ? 6.5 : -3.0
            } else if (workLeft || workRight) && !(lessLeft && lessRight) {
                delta += (cand == "काम") ? 3.0 : -1.5
            }
        }
        for (p3, p1) in past3pPluralPairs {
            if (cand == p3 || cand == p1) && candSet.contains(p3) && candSet.contains(p1) {
                var subjIs1s = false
                var subjIs3p = false
                for w in left.reversed() {
                    if subj1s.contains(w) { subjIs1s = true; break }
                    if subj3p.contains(w) || w == "जना" || w == "मान्छे" || w == "साथी" ||
                        (w.unicodeScalars.count >= 5 && (w.hasSuffix("हरू") || w.hasSuffix("हरु"))) {
                        subjIs3p = true; break
                    }
                }
                if subjIs3p {
                    delta += (cand == p3) ? 3.5 : -2.5
                } else if subjIs1s {
                    delta += (cand == p1) ? 2.5 : -1.5
                }
            }
        }
        if copulaSet.contains(cand) {
            let copCnt = copulaSet.filter { candSet.contains($0) }.count
            if copCnt >= 2 {
                var subj: String? = nil
                for w in left.reversed() {
                    if subj1s.contains(w) { subj = "1s"; break }
                    if subj2.contains(w) { subj = "2"; break }
                    if subj1p.contains(w) { subj = "1p"; break }
                    if subj3p.contains(w) || (w.unicodeScalars.count >= 5 && (w.hasSuffix("हरू") || w.hasSuffix("हरु"))) {
                        subj = "3p"; break
                    }
                }
                switch (subj, cand) {
                case ("1s", "छु"): delta += 1.8
                case ("2", "छौ"): delta += 1.8
                case ("1p", "छौँ"), ("1p", "छौं"): delta += 1.8
                case ("3p", "छन्"): delta += 1.8
                default: break
                }
            }
        }
        return delta
    }

    public static func rerankCandidates(
        _ cands: [(String, Double)],
        leftContext: [String],
        rightContext: String? = nil,
        roman: String? = nil,
        lm: BigramScoreSource? = nil,
        ctxTable: Ctx1Table? = nil
    ) -> [(String, Double)] {
        let trimmed = leftContext.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        let left = trimmed.count > 4 ? Array(trimmed.suffix(4)) : trimmed
        let nxt = resolveRightContext(rightContext)
        if cands.count < 2 || (left.isEmpty && nxt.isEmpty) {
            return cands
        }

        let prev1 = left.last ?? ""
        let prev2 = left.count >= 2 ? left[left.count - 2] : ""
        let romanL = roman?.lowercased() ?? ""

        var work = cands
        let topSc = work[0].1
        let hasWord: (String) -> Bool = { w in work.contains { $0.0 == w } }

        if (romanL == "din" || romanL == "deen") && hasWord("दिन") && !hasWord("दीन") {
            let last2 = left.suffix(2)
            if deenContext.contains(prev1) || deenContext.contains(nxt) || last2.contains(where: { deenContext.contains($0) }) {
                work.append(("दीन", topSc - 9.5))
            }
        } else if (romanL == "basna" || romanL == "baasna")
            && hasWord("बस्न")
            && !hasWord("बास्ना")
            && (basnaAromaLeft.contains(prev1) || basnaAromaRight.contains(nxt)) {
            work.append(("बास्ना", topSc - 2.5))
        }

        let candSet = Set(work.map { $0.0 })
        var triBoost: [String: Double] = [:]
        if !prev2.isEmpty && !prev1.isEmpty {
            let sk2 = lmSkel(prev2)
            let sk1 = lmSkel(prev1)
            for (w, _) in curatedTrigrams(sk2, sk1) {
                triBoost[w] = 0.85
            }
            if let tbl = ctxTable {
                for (w, q) in tbl.lookupTrigram(prev2: prev2, prev1: prev1) {
                    let b = 0.75 * (Double(q) / 65535.0)
                    if b > (triBoost[w] ?? 0.0) {
                        triBoost[w] = b
                    }
                }
            }
        }

        var scored: [(Double, Int, String)] = []
        scored.reserveCapacity(work.count)
        for (idx, (w, sc)) in work.enumerated() {
            var adj = sc + ruleDelta(cand: w, candSet: candSet, prev1: prev1, left: left, nxt: nxt)
            if let b = triBoost[w] { adj += b }
            if let lmRef = lm {
                if !prev1.isEmpty { adj += 0.35 * lmRef.lp(prev: prev1, curr: w, alpha: 0.85) }
                if !nxt.isEmpty { adj += 0.30 * lmRef.lp(prev: w, curr: nxt, alpha: 0.85) }
            }
            if (romanL == "kti" && w == "केटी") || (romanL == "kta" && w == "केटा") {
                adj += 2.5
            }
            scored.append((adj, idx, w))
        }
        scored.sort { a, b in
            if a.0 != b.0 { return a.0 > b.0 }
            return a.1 < b.1
        }
        return scored.map { ($0.2, $0.0) }
    }

    /// 1-word retrospective disambiguation for an auto-committed previous word when `nextWord`
    /// is committed. Never call when the previous word was explicitly chosen by the user.
    public static func rerankPreviousWord(
        prevCommitted: String,
        prevBaseCandidates: [(String, Double)],
        prevLeftContext: [String],
        prevRoman: String?,
        nextWord: String,
        lm: BigramScoreSource? = nil,
        ctxTable: Ctx1Table? = nil
    ) -> String? {
        guard !prevCommitted.isEmpty,
              !nextWord.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              prevBaseCandidates.count >= 2 else {
            return nil
        }
        let reranked = rerankCandidates(
            prevBaseCandidates,
            leftContext: prevLeftContext,
            rightContext: nextWord,
            roman: prevRoman,
            lm: lm,
            ctxTable: ctxTable
        )
        guard let best = reranked.first?.0, best != prevCommitted else { return nil }
        return best
    }

    public static func extractLeftWords(_ leftText: String, maxWords: Int = 4) -> [String] {
        let trimmedAll = leftText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedAll.isEmpty else { return [] }
        let tail = leftText.count > 160 ? String(leftText.suffix(160)) : leftText
        var sliceStart = tail.startIndex
        for idx in tail.indices.reversed() {
            let ch = tail[idx]
            if ch == "\n" || ch == "।" || ch == "." || ch == "!" || ch == "?" || ch == ";" || ch == "," {
                sliceStart = tail.index(after: idx)
                break
            }
        }
        let slice = tail[sliceStart...].trimmingCharacters(in: .whitespacesAndNewlines)
        guard !slice.isEmpty else { return [] }
        let parts = slice.split(whereSeparator: { $0.isWhitespace }).map(String.init)
        return parts.count > maxWords ? Array(parts.suffix(maxWords)) : parts
    }
}

public enum Ctx1Error: Error, Equatable, Sendable {
    case invalidMagic
    case unsupportedVersion(UInt16)
    case corruptOffsets
}

/// Zero-copy binary context table (`CTX1`) mirroring `context_rerank.rs::Ctx1Table`.
public final class Ctx1Table: Sendable {
    private let buf: Data
    private let nVocab: Int
    private let nUni: Int
    private let nBi: Int
    private let vocabOff: Int
    private let uniOff: Int
    private let biOff: Int
    private let recsOff: Int
    private let poolOff: Int

    public init(data: Data) throws {
        guard data.count >= 40,
              data[0] == UInt8(ascii: "C"),
              data[1] == UInt8(ascii: "T"),
              data[2] == UInt8(ascii: "X"),
              data[3] == UInt8(ascii: "1") else {
            throw Ctx1Error.invalidMagic
        }
        func u16(_ o: Int) -> UInt16 {
            UInt16(data[o]) | (UInt16(data[o + 1]) << 8)
        }
        func u32(_ o: Int) -> Int {
            Int(UInt32(data[o])
                | (UInt32(data[o + 1]) << 8)
                | (UInt32(data[o + 2]) << 16)
                | (UInt32(data[o + 3]) << 24))
        }
        let ver = u16(4)
        guard ver == ContextualReranker.ctx1Version else {
            throw Ctx1Error.unsupportedVersion(ver)
        }
        let nVocab = u32(8)
        let nUni = u32(12)
        let nBi = u32(16)
        let vocabOff = u32(20)
        let uniOff = u32(24)
        let biOff = u32(28)
        let recsOff = u32(32)
        let poolOff = u32(36)
        guard 40 <= vocabOff
                && vocabOff <= uniOff
                && uniOff <= biOff
                && biOff <= recsOff
                && recsOff <= poolOff
                && poolOff <= data.count else {
            throw Ctx1Error.corruptOffsets
        }
        self.buf = data
        self.nVocab = nVocab
        self.nUni = nUni
        self.nBi = nBi
        self.vocabOff = vocabOff
        self.uniOff = uniOff
        self.biOff = biOff
        self.recsOff = recsOff
        self.poolOff = poolOff
    }

    private func u16At(_ o: Int) -> UInt16 {
        UInt16(buf[o]) | (UInt16(buf[o + 1]) << 8)
    }

    private func u32At(_ o: Int) -> Int {
        Int(UInt32(buf[o])
            | (UInt32(buf[o + 1]) << 8)
            | (UInt32(buf[o + 2]) << 16)
            | (UInt32(buf[o + 3]) << 24))
    }

    private func vocabWord(_ wid: Int) -> String {
        guard wid >= 0 && wid < nVocab else { return "" }
        let base = vocabOff + wid * 6
        let off = u32At(base)
        let ln = Int(u16At(base + 4))
        let start = poolOff + off
        guard start >= 0 && start + ln <= buf.count else { return "" }
        return String(data: buf[start..<(start + ln)], encoding: .utf8) ?? ""
    }

    private func compareSlice(start: Int, len: Int, keyBytes: [UInt8]) -> Int {
        let minLen = min(len, keyBytes.count)
        for i in 0..<minLen {
            let a = Int(buf[start + i])
            let b = Int(keyBytes[i])
            if a != b { return a - b }
        }
        return len - keyBytes.count
    }

    private func bsearch(tableOff: Int, count: Int, keyBytes: [UInt8]) -> [(String, UInt16)] {
        guard count > 0 else { return [] }
        var lo = 0
        var hi = count
        while lo < hi {
            let mid = lo + (hi - lo) / 2
            let base = tableOff + mid * 12
            let koff = u32At(base)
            let kln = Int(u16At(base + 4))
            let cmp = compareSlice(start: poolOff + koff, len: kln, keyBytes: keyBytes)
            if cmp == 0 {
                let roff = u32At(base + 6)
                let rcnt = Int(buf[base + 10])
                var out: [(String, UInt16)] = []
                out.reserveCapacity(rcnt)
                for i in 0..<rcnt {
                    let rb = recsOff + roff + i * 6
                    let wid = u32At(rb)
                    let q = u16At(rb + 4)
                    out.append((vocabWord(wid), q))
                }
                return out
            } else if cmp < 0 {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return []
    }

    public func lookupBigram(prev1: String) -> [(String, UInt16)] {
        guard !prev1.isEmpty, nUni > 0 else { return [] }
        let sk = ContextualReranker.lmSkel(prev1)
        return bsearch(tableOff: uniOff, count: nUni, keyBytes: Array(sk.utf8))
    }

    public func lookupTrigram(prev2: String, prev1: String) -> [(String, UInt16)] {
        guard !prev2.isEmpty, !prev1.isEmpty, nBi > 0 else { return [] }
        let key = "\(ContextualReranker.lmSkel(prev2))\t\(ContextualReranker.lmSkel(prev1))"
        return bsearch(tableOff: biOff, count: nBi, keyBytes: Array(key.utf8))
    }

    public static func serialize(
        unigramNext: [String: [(String, Double)]],
        trigramNext: [String: [(String, Double)]]? = nil,
        maxPerKey: Int = 8
    ) -> Data {
        var vocabId: [String: UInt32] = [:]
        var vocabList: [String] = []
        func intern(_ w: String) -> UInt32 {
            if let id = vocabId[w] { return id }
            let id = UInt32(vocabList.count)
            vocabId[w] = id
            vocabList.append(w)
            return id
        }

        func appendU16(_ data: inout Data, _ v: UInt16) {
            data.append(UInt8(v & 0xFF))
            data.append(UInt8((v >> 8) & 0xFF))
        }
        func appendU32(_ data: inout Data, _ v: UInt32) {
            data.append(UInt8(v & 0xFF))
            data.append(UInt8((v >> 8) & 0xFF))
            data.append(UInt8((v >> 16) & 0xFF))
            data.append(UInt8((v >> 24) & 0xFF))
        }

        var uniItems: [([UInt8], [(UInt32, UInt16)])] = []
        for (k, vals) in unigramNext where !k.isEmpty && !vals.isEmpty {
            let top = vals.sorted { a, b in
                a.1 != b.1 ? a.1 > b.1 : a.0 < b.0
            }.prefix(maxPerKey)
            let mx = top.map { $0.1 }.max() ?? 0.0
            let scale = mx > 0.0 ? 65535.0 / mx : 1.0
            let recs = top.map { (w, v) in
                (intern(w), UInt16(min(65535.0, max(1.0, (v * scale).rounded()))))
            }
            uniItems.append((Array(k.utf8), recs))
        }
        uniItems.sort { $0.0.lexicographicallyPrecedes($1.0) }

        var biItems: [([UInt8], [(UInt32, UInt16)])] = []
        if let tri = trigramNext {
            for (k, vals) in tri where !k.isEmpty && !vals.isEmpty {
                let top = vals.sorted { a, b in
                    a.1 != b.1 ? a.1 > b.1 : a.0 < b.0
                }.prefix(maxPerKey)
                let mx = top.map { $0.1 }.max() ?? 0.0
                let scale = mx > 0.0 ? 65535.0 / mx : 1.0
                let recs = top.map { (w, v) in
                    (intern(w), UInt16(min(65535.0, max(1.0, (v * scale).rounded()))))
                }
                biItems.append((Array(k.utf8), recs))
            }
        }
        biItems.sort { $0.0.lexicographicallyPrecedes($1.0) }

        var pool = Data()
        func pushPool(_ bytes: [UInt8]) -> (UInt32, UInt16) {
            let off = UInt32(pool.count)
            pool.append(contentsOf: bytes)
            return (off, UInt16(bytes.count))
        }
        let vocabSpans = vocabList.map { pushPool(Array($0.utf8)) }
        let uniKeySpans = uniItems.map { pushPool($0.0) }
        let biKeySpans = biItems.map { pushPool($0.0) }

        var recsBuf = Data()
        let uniRecSpans: [(UInt32, UInt8)] = uniItems.map { (_, recs) in
            let off = UInt32(recsBuf.count)
            for (wid, q) in recs {
                appendU32(&recsBuf, wid)
                appendU16(&recsBuf, q)
            }
            return (off, UInt8(recs.count))
        }
        let biRecSpans: [(UInt32, UInt8)] = biItems.map { (_, recs) in
            let off = UInt32(recsBuf.count)
            for (wid, q) in recs {
                appendU32(&recsBuf, wid)
                appendU16(&recsBuf, q)
            }
            return (off, UInt8(recs.count))
        }

        let vocabOff = UInt32(40)
        let uniOff = vocabOff + UInt32(vocabSpans.count * 6)
        let biOff = uniOff + UInt32(uniItems.count * 12)
        let recsOff = biOff + UInt32(biItems.count * 12)
        let poolOff = recsOff + UInt32(recsBuf.count)

        var out = Data(capacity: Int(poolOff) + pool.count)
        out.append(contentsOf: [UInt8(ascii: "C"), UInt8(ascii: "T"), UInt8(ascii: "X"), UInt8(ascii: "1")])
        appendU16(&out, ContextualReranker.ctx1Version)
        appendU16(&out, 0)
        appendU32(&out, UInt32(vocabSpans.count))
        appendU32(&out, UInt32(uniItems.count))
        appendU32(&out, UInt32(biItems.count))
        appendU32(&out, vocabOff)
        appendU32(&out, uniOff)
        appendU32(&out, biOff)
        appendU32(&out, recsOff)
        appendU32(&out, poolOff)

        for (off, ln) in vocabSpans {
            appendU32(&out, off)
            appendU16(&out, ln)
        }
        for i in 0..<uniItems.count {
            let (koff, kln) = uniKeySpans[i]
            let (roff, rcnt) = uniRecSpans[i]
            appendU32(&out, koff); appendU16(&out, kln); appendU32(&out, roff); out.append(rcnt); out.append(0)
        }
        for i in 0..<biItems.count {
            let (koff, kln) = biKeySpans[i]
            let (roff, rcnt) = biRecSpans[i]
            appendU32(&out, koff); appendU16(&out, kln); appendU32(&out, roff); out.append(rcnt); out.append(0)
        }
        out.append(recsBuf)
        out.append(pool)
        return out
    }
}

/// Top-3 spacebar next-word predictor mirroring `context_rerank.rs::NextWordPredictor`.
public final class NextWordPredictor: @unchecked Sendable {
    private let lex: TlmLexiconProtocol?
    private let lock = NSLock()
    private var skelSurface: [String: String]?
    private var bigramCache: [String: [(String, Double)]] = [:]

    public init(lex: TlmLexiconProtocol? = nil) {
        self.lex = lex
    }

    private func getSkelSurface() -> [String: String] {
        lock.lock()
        if let existing = skelSurface {
            lock.unlock()
            return existing
        }
        lock.unlock()

        var best: [String: (String, Int)] = [:]
        lex?.forEachTopWords(limit: 8_000) { rawW, freq in
            guard freq >= 50 else { return }
            let w = ContextualReranker.academyNorm(rawW)
            guard ContextualReranker.isValidNextWord(w) else { return }
            let sk = ContextualReranker.lmSkel(w)
            let effFreq = freq + (w != rawW ? 1 : 0)
            if let cur = best[sk] {
                if effFreq > cur.1 || (effFreq == cur.1 && w < cur.0) {
                    best[sk] = (w, effFreq)
                }
            } else {
                best[sk] = (w, effFreq)
            }
        }
        var map: [String: String] = [:]
        map.reserveCapacity(best.count)
        for (k, v) in best { map[k] = v.0 }

        lock.lock()
        skelSurface = map
        lock.unlock()
        return map
    }

    private func lmBigramsForSkel(_ lm: BigramScoreSource, _ prevSk: String) -> [(String, Double)] {
        lock.lock()
        if let hit = bigramCache[prevSk] {
            lock.unlock()
            return hit
        }
        lock.unlock()

        let surface = getSkelSurface()
        var out: [(String, Double)] = []
        let items = lm.bigramsFor(prevSkel: prevSk)
        if !items.isEmpty {
            var seen = Set<String>()
            for (nsk, cnt) in items {
                let surf: String? = surface[nsk] ?? {
                    let cand = ContextualReranker.academyNorm(nsk)
                    return ContextualReranker.isValidNextWord(cand) ? cand : nil
                }()
                if let s = surf, ContextualReranker.isValidNextWord(s), seen.insert(s).inserted {
                    out.append((s, log(cnt + 1.0)))
                    if out.count >= 12 { break }
                }
            }
        }

        lock.lock()
        if bigramCache.count > 4096 { bigramCache.removeAll(keepingCapacity: true) }
        bigramCache[prevSk] = out
        lock.unlock()
        return out
    }

    public func predictNext(
        leftContext: [String],
        limit: Int = 3,
        lm: BigramScoreSource? = nil,
        ctxTable: Ctx1Table? = nil
    ) -> [String] {
        let k = max(1, limit)
        let left = leftContext.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        if left.isEmpty {
            return Array(ContextualReranker.defaultStarters.prefix(k))
        }

        let prev1 = left[left.count - 1]
        let prev2 = left.count >= 2 ? left[left.count - 2] : ""
        let sk1 = ContextualReranker.lmSkel(prev1)
        let sk2 = prev2.isEmpty ? "" : ContextualReranker.lmSkel(prev2)

        var scores: [String: Double] = [:]
        func addCand(_ rawW: String, _ sc: Double) {
            let w = ContextualReranker.academyNorm(rawW)
            guard ContextualReranker.isValidNextWord(w), w != prev1 else { return }
            scores[w, default: 0.0] += sc
        }

        if !sk2.isEmpty {
            for (w, sc) in ContextualReranker.curatedTrigrams(sk2, sk1) {
                addCand(w, 3.0 * sc)
            }
            if let tbl = ctxTable {
                for (w, q) in tbl.lookupTrigram(prev2: prev2, prev1: prev1) {
                    addCand(w, 25.0 * (Double(q) / 65535.0))
                }
            }
        }

        for (w, sc) in ContextualReranker.curatedBigrams(sk1) {
            addCand(w, 2.0 * sc)
        }

        if let tbl = ctxTable {
            for (w, q) in tbl.lookupBigram(prev1: prev1) {
                addCand(w, 12.0 * (Double(q) / 65535.0))
            }
        } else if let lmRef = lm {
            for (w, sc) in lmBigramsForSkel(lmRef, sk1) {
                addCand(w, sc)
            }
        }

        let ranked = scores.sorted { a, b in
            a.value != b.value ? a.value > b.value : a.key < b.key
        }
        var out = ranked.prefix(k).map { $0.key }
        if out.count < k {
            for fb in ContextualReranker.defaultFallbackNext {
                if fb != prev1 && !out.contains(fb) {
                    out.append(fb)
                    if out.count >= k { break }
                }
            }
        }
        return out
    }
}
