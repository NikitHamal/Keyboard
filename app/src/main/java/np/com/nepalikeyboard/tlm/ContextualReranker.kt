package np.com.nepalikeyboard.tlm

import java.io.ByteArrayOutputStream
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Fast IME-time Nepali contextual homograph/homophone reranker, CTX1 zero-copy binary table,
 * 1-word retrospective disambiguator, and top-3 spacebar next-word predictor.
 *
 * Mirrored 1:1 with `transliteration` (`context_rerank.rs` / `docs/tlm.js`).
 */
object ContextualReranker {

    const val CTX1_VERSION: Int = 1

    private const val NASAL_FOLLOW = "कखगघचछजझटठडढतथदधपफबभ"

    private val NEXT_WORD_BLOCK_JOIN = hashSetOf(
        "ले", "लाई", "मा", "बाट", "देखि", "सम्म", "सँग", "सँगै", "भन्दा",
        "हरू", "हरु", "का", "की", "को", "हरूलाई", "हरूमा", "हरूको", "हरूले",
        "हरूका", "हरूबाट", "हरूसँग", "प्रति", "तिर", "मै",
    )

    private val VALID_SINGLE_CHAR_WORDS = hashSetOf("म", "र", "त", "छ", "ऊ", "न")

    val DEFAULT_STARTERS = listOf("म", "यो", "आज", "तपाईं", "हामी", "नेपाल", "के", "अहिले")
    val DEFAULT_FALLBACK_NEXT = listOf("पनि", "छ", "र", "हो", "नै", "त", "यो", "छैन")

    private val JANA_MODAL_NEXT = hashSetOf(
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
    )

    private val QUANTIFIER_WORDS = hashSetOf(
        "एक", "दुई", "दुइ", "तीन", "तिन", "चार", "पाँच", "पाच", "छ", "सात", "आठ", "नौ",
        "दस", "दश", "एघार", "बाह्र", "तेह्र", "चौध", "पन्ध्र", "सोह्र", "सत्र", "अठार", "उन्नाइस",
        "बीस", "बिस", "तीस", "तिस", "चालीस", "चालिस", "पचास", "साठी", "सत्तरी", "असी", "नब्बे",
        "सय", "हजार", "लाख", "करोड", "दर्जन",
        "कति", "धेरै", "थोरै", "केही", "केहि", "सबै", "प्रत्येक", "जम्मा", "अरू", "अरु", "अर्को",
        "दुवै", "तिनै", "चारै", "पाँचै", "कयौँ", "कयौं", "अनेक", "सयौँ", "हजारौँ", "कतिपय", "दुइटा",
    )

    private val JANA_VERB_FRAME_LEFT = hashSetOf(
        "घर", "एयरपोर्ट", "अफिस", "कार्यालय", "स्कुल", "विद्यालय", "कलेज", "बजार", "अस्पताल",
        "काठमाडौँ", "काठमाडौं", "पोखरा", "ललितपुर", "भक्तपुर", "विदेश", "नेपाल", "भारत", "अमेरिका",
        "त्यहाँ", "यहाँ", "कहाँ", "उता", "यता", "बाहिर", "भित्र", "माथि", "तल", "टाढा", "नजिक",
        "गाउँ", "सहर", "मन्दिर", "होटल", "रेस्टुरेन्ट", "सिनेमा", "पार्क", "बैंक", "थाना", "स्टेशन",
        "भोलि", "आज", "अहिले", "छिट्टै", "सँगै", "एक्लै", "फेरि", "चाँडै", "बिहान", "बेलुका",
        "मलाई", "हामीलाई", "तिमीलाई", "तपाईंलाई", "उसलाई", "उनलाई", "घुम्न", "भेट्न", "पढ्न", "काम",
    )

    private val VERB_FRAME_SUFFIXES = arrayOf(
        "तिर", "मा", "बाट", "सम्म", "तर्फ", "अगाडि", "पछाडि", "भित्र", "बाहिर",
    )

    private val PANI_LEFT_TRIGGERS = hashSetOf(
        "चिसो", "तातो", "पिउने", "खाने", "शुद्ध", "वर्षा", "बर्सा", "सफा", "फोहोर",
        "गिलास", "बोतल", "धारा", "धारामा", "इनार", "नदी", "खोला", "कुवा", "ट्याङ्की",
        "मनतातो", "उमालेको", "फिल्टर", "मिनरल", "नुहाउने", "झरी", "बर्सात", "खोलाको",
        "नदीको", "धाराको", "इनारको", "वर्षाको", "हल्का", "मीठो", "मिठो", "नुनिलो", "गहिरो",
        "बरफ", "हिउँ", "बर्षा",
    )

    private val PANI_RIGHT_TRIGGERS = hashSetOf(
        "पर्‍यो", "पर्यो", "पर्छ", "पर्दै", "परिरहेको", "परेन", "पर्दैन", "पर्ने", "परेको",
        "पिउनु", "पिउन", "पिउँछु", "पिएँ", "पिउँदै", "पिएर", "पिउँछ",
        "ल्याउनु", "ल्याऊ", "ल्याइदिनुहोस्", "ल्याइदिनुस्", "ल्याइदेऊ",
        "दिनुहोस्", "दिनुस्", "चाहियो", "चाहिएको", "बग्यो", "बग्छ", "बग्दै",
        "भर्नु", "भरेँ", "सकियो", "चिसो", "तातो", "उमाल्नु", "तताउनु", "खन्याउनु", "छर्कनु",
    )

    private val PANI_GENERAL_SUBJ = hashSetOf("म", "तिमी", "हामी", "तपाईं", "ऊ", "उनी", "यो", "त्यो", "उनीहरू", "तिनीहरू")
    private val DEEN_CONTEXT = hashSetOf("दुःखी", "दुखी", "दुःख", "हीन", "असहाय", "गरीब", "गरिब", "दयाल", "बन्धु", "नाथ", "दरिद्र")
    private val EGG_LEFT = hashSetOf("कुखुराको", "हाँसको", "उसिनेको", "उसिनेर", "तारेको", "काँचो", "अण्डा", "कुखुरा", "हाँस")
    private val EGG_RIGHT = hashSetOf("पार्नु", "पार्छ", "पार्‍यो", "पारेको", "पार्दै", "उसिन", "उसिन्नु", "तार्नु", "फुट्यो")
    private val FLOWER_CONTEXT = hashSetOf(
        "रातो", "पहेँलो", "पहेलो", "सेतो", "नीलो", "गुलाबी", "गुलाबको", "सयपत्री", "मखमली",
        "कमलको", "बगैँचाको", "बगैंचाको", "सुन्दर", "सुगन्धित", "ताजा", "फुल्छ", "फुल्यो",
        "फुलेको", "फुल्दै", "चढाउनु", "माला", "बगैँचा", "बगैंचा", "पुजा", "पूजा", "थुँगा",
    )
    private val MOON_CONTEXT = hashSetOf(
        "आकाशमा", "आकाशको", "आकाश", "रातको", "राति", "पूर्णिमाको", "पूर्णिमा", "चम्किलो",
        "तारा", "उदायो", "उदाउँछ", "उदाएको", "किरण", "उज्यालो", "चाँदनी", "गगनमा",
    )
    private val PURA_COMPLETE_LEFT = hashSetOf(
        "काम", "सपना", "इच्छा", "आशा", "लक्ष्य", "योजना", "वाचा", "कोर्स", "पाठ", "अध्ययन",
        "तयारी", "प्रक्रिया", "जिम्मेवारी", "कर्तव्य", "अवधि", "समय", "जीवन",
    )
    private val PURA_COMPLETE_RIGHT = hashSetOf(
        "भयो", "भएन", "गर्नु", "गर्छु", "गरेँ", "गर्‍यो", "गर्यो", "हुन्छ", "हुनेछ", "गरेको",
        "गर्न", "गर्दै", "पार्नु", "पारेँ", "दिन", "रात", "वर्ष", "महिना", "हप्ता", "समय", "जीवन",
    )
    private val ARROW_BANK_CONTEXT = hashSetOf(
        "धनुष", "धनु", "बाण", "कमान", "नदीको", "नदी", "खोलाको", "खोला", "समुद्रको", "गङ्गाको", "बागमतीको",
        "हान्नु", "हान्यो", "हान्दै", "चलाउनु", "चलायो", "लाग्यो", "निशाना",
    )
    private val KI_FEM_NEXT = hashSetOf(
        "आमा", "दिदी", "बहिनी", "छोरी", "श्रीमती", "पत्नी", "बुहारी", "भाउजू", "भाउजु",
        "काकी", "माइजू", "माइजु", "फुपू", "फुपु", "सानीमा", "ठूलीआमा", "ठुलीआमा", "हजुरआमा",
        "नातिनी", "भतिजी", "भान्जी", "साली", "सासू", "सासु", "नन्द", "प्रेमिका", "केटी",
        "महिला", "नारी", "युवती", "बालिका", "रानी", "राजकुमारी", "देवी", "शिक्षिका", "छात्रा",
        "राम्री", "नराम्री", "सुन्दरी", "प्यारी", "सानी", "ठूली", "ठुली", "काली", "गोरी",
        "जेठी", "माइली", "साइली", "कान्छी", "एक्ली", "थिइन्", "छिन्", "भइन्", "गएकी", "आएकी",
    )
    private val KI_NON_POSS_PREV = hashSetOf(
        "", "हो", "होइन", "छ", "छैन", "थियो", "भन्यो", "भनेँ", "भन्छन्", "सोध्यो", "थाहा",
        "र", "तर", "अनि", "पनि", "त", "कि", "वा", "अथवा",
    )
    private val KHAN_EXTRA_NEXT = hashSetOf(
        "जान्छु", "गएँ", "गयौँ", "गयो", "गएको", "आएँ", "आऊ", "आयो", "आउनुहोस्", "बसेँ", "बस्यो",
    )
    private val KHANA_NOUN_LEFT = hashSetOf(
        "मिठो", "मीठो", "तातो", "चिसो", "बिहानको", "बेलुकाको", "दिउँसोको", "नेपाली", "घरको", "होटलको", "रातिको",
    )
    private val KHANA_NOUN_RIGHT = hashSetOf(
        "खायो", "खाएँ", "खान्छु", "खाँदै", "खाएर", "खानुहोस्", "खानु", "खान",
        "पकाउनु", "पकाएँ", "पकाउँदै", "पकायो", "पकाउने", "बनाउनु", "तयार", "पाक्यो", "मिठो", "मीठो",
    )
    private val BASNA_AROMA_LEFT = hashSetOf(
        "मिठो", "मीठो", "राम्रो", "नमिठो", "सुगन्धित", "फूलको", "अत्तरको", "चियाको", "खानाको", "धूपको", "कफीको", "माटोको",
    )
    private val BASNA_AROMA_RIGHT = hashSetOf("आयो", "आउँछ", "आइरहेको", "आउँदै", "चल्छ", "चल्यो", "फैलियो")
    private val SUBJ_1S = hashSetOf("म", "मैले")
    private val SUBJ_2 = hashSetOf("तिमी", "तिमीले")
    private val SUBJ_1P = hashSetOf("हामी", "हामीले", "हामीहरू", "हामीहरूले")
    private val SUBJ_3P = hashSetOf(
        "उनीहरू", "तिनीहरू", "तपाईंहरू", "सबै", "मानिसहरू", "विद्यार्थीहरू", "बच्चाहरू", "नेताहरू", "साथीहरू", "उनी", "उहाँ",
    )
    private val KAM_LESS_LEFT = hashSetOf(
        "पैसा", "बजेट", "समय", "मूल्य", "दाम", "भार", "तौल", "उमेर", "तापक्रम", "संख्या",
        "खर्च", "दूरी", "लम्बाइ", "उचाइ", "शक्ति", "क्षमता", "सम्भावना", "अलि", "एकदम", "धेरै",
    )
    private val KAM_LESS_RIGHT = hashSetOf(
        "पर्‍यो", "पर्यो", "पर्छ", "भयो", "हुन्छ", "छ", "छैन", "गर्नु", "गर्न", "गरेको", "हुँदै", "मात्र", "मात्रा",
    )
    private val KAAM_WORK_LEFT = hashSetOf(
        "मेरो", "तिम्रो", "हाम्रो", "तपाईंको", "उसको", "उनको", "अफिसको", "घरको", "नयाँ", "ठूलो", "जरुरी", "सरकारी",
    )
    private val KAAM_WORK_RIGHT = hashSetOf(
        "सकियो", "बाँकी", "बाकी", "गर्न", "गर्नु", "गर्छु", "गरेँ", "गरे", "गर्दै", "छ", "पाएँ", "खोज्दै",
    )
    private val PAST_3P_PLURAL_PAIRS = listOf(
        "आए" to "आएँ",
        "गए" to "गएँ",
        "खाए" to "खाएँ",
        "भए" to "भएँ",
        "बसे" to "बसेँ",
    )
    private val KATA_WHERE_RIGHT = hashSetOf(
        "जान", "जाने", "गए", "गयो", "गयौ", "गयौं", "गयौँ", "गएँ", "गएको", "गएकी",
        "जान्छु", "जान्छौ", "जान्छ", "जाँदै", "हिँडेको", "हिँड्यौ", "पुग्यौ", "पुग्यो",
        "तिर", "बाट", "पट्टि", "आएको",
    )
    private val KATHA_STORY_CTX = hashSetOf(
        "सुनाउ", "सुनाऊ", "सुनाउनु", "पढ्न", "पढेँ", "पढ्यो", "लेख्न", "लेख्यो",
        "राम्रो", "रोचक", "लामो", "छोटो", "लोक", "पुस्तक", "किताब", "भन", "भन्नु",
    )
    private val COPULA_SET = hashSetOf("छ", "छु", "छन्", "छौ", "छौँ", "छौं")

    /** Skeleton normalization matching `CompactLM` / `lm_skel`. */
    fun lmSkel(s: String): String {
        val tmp = StringBuilder(s.length)
        for (c in s) {
            when (c) {
                '\u200d', '\u200c' -> {}
                'ी' -> tmp.append('ि')
                'ू' -> tmp.append('ु')
                'ई' -> tmp.append('इ')
                'ऊ' -> tmp.append('उ')
                'ँ' -> tmp.append('ं')
                'श', 'ष' -> tmp.append('स')
                'ण' -> tmp.append('न')
                'व' -> tmp.append('ब')
                'ृ' -> tmp.append("रि")
                else -> tmp.append(c)
            }
        }
        val replaced = tmp.toString().replace("ङ्", "ं").replace("ञ्", "ं")
        val out = StringBuilder(replaced.length)
        for (i in replaced.indices) {
            if (replaced[i] == 'ं' && i + 1 < replaced.length && NASAL_FOLLOW.indexOf(replaced[i + 1]) >= 0) {
                out.append('न')
            } else {
                out.append(replaced[i])
            }
        }
        while (out.isNotEmpty() && out[out.length - 1] == '्') {
            out.setLength(out.length - 1)
        }
        return out.toString()
    }

    fun academyNorm(w: String): String = when (w) {
        "छन" -> "छन्"
        "हुन" -> "हुन्"
        "छैनन" -> "छैनन्"
        "थिएनन" -> "थिएनन्"
        "गर्छन" -> "गर्छन्"
        "जान्छन" -> "जान्छन्"
        "आउँछन" -> "आउँछन्"
        "सक्छन" -> "सक्छन्"
        "पर्छन" -> "पर्छन्"
        "हुन्छन" -> "हुन्छन्"
        "बस्छन" -> "बस्छन्"
        "खान्छन" -> "खान्छन्"
        "हेर्नुहोस" -> "हेर्नुहोस्"
        "आउनुहोस" -> "आउनुहोस्"
        "गर्नुहोस" -> "गर्नुहोस्"
        "दिनुहोस" -> "दिनुहोस्"
        "बस्नुहोस" -> "बस्नुहोस्"
        "लिनुहोस" -> "लिनुहोस्"
        "भन्नुहोस" -> "भन्नुहोस्"
        "जानुहोस" -> "जानुहोस्"
        "तपाई" -> "तपाईं"
        else -> w
    }

    private fun romanLookaheadToDev(tokLower: String): String = when (tokLower) {
        "parxa", "parchha", "parcha" -> "पर्छ"
        "pardaina" -> "पर्दैन"
        "paryo" -> "पर्‍यो"
        "parne" -> "पर्ने"
        "pareko" -> "परेको"
        "parla" -> "पर्ला"
        "paidaina", "paaidaina" -> "पाइँदैन"
        "painxa", "painchha" -> "पाइन्छ"
        "thalyo" -> "थाल्यो"
        "thale" -> "थाले"
        "thaleko" -> "थालेको"
        "thalin" -> "थालिन्"
        "sakinxa", "sakinchha", "sakincha" -> "सकिन्छ"
        "sakxa", "sakchha", "sakcha" -> "सक्छ"
        "sakne" -> "सक्ने"
        "sakdina" -> "सक्दिन"
        "sakena" -> "सकेन"
        "sakiena" -> "सकिएन"
        "sakla" -> "सक्ला"
        "hudaina", "hundaina" -> "हुँदैन"
        "hunxa", "hunchha", "huncha" -> "हुन्छ"
        "man", "mann" -> "मन"
        "lagyo" -> "लाग्यो"
        "lagxa", "lagchha" -> "लाग्छ"
        "lageko" -> "लागेको"
        "lageka" -> "लागेका"
        "khojeko" -> "खोजेको"
        "khoje" -> "खोजेँ"
        "khojdai" -> "खोज्दै"
        "chahanxu", "chahanchhu" -> "चाहन्छु"
        "chahanxa", "chahanchha" -> "चाहन्छ"
        "milxa", "milchha" -> "मिल्छ"
        "mildaina" -> "मिल्दैन"
        "dinuhos" -> "दिनुहोस्"
        "dinus" -> "दिनुस्"
        "deu" -> "देऊ"
        "nadinu" -> "नदिनु"
        "tayar", "tayaar" -> "तयार"
        "pardai" -> "पर्दै"
        "pariraheko" -> "परिरहेको"
        "parena" -> "परेन"
        "piunu" -> "पिउनु"
        "piun" -> "पिउन"
        "piuxu", "piuchhu" -> "पिउँछु"
        "piye" -> "पिएँ"
        "lyaunu" -> "ल्याउनु"
        "lyau" -> "ल्याऊ"
        "chahiyo" -> "चाहियो"
        "chahiyeko" -> "चाहिएको"
        "bagyo" -> "बग्यो"
        "bharnu" -> "भर्नु"
        "sakiyo" -> "सकियो"
        "khayo" -> "खायो"
        "khaye" -> "खाएँ"
        "khanxu", "khanchhu" -> "खान्छु"
        "pakaunu" -> "पकाउनु"
        "pakaye" -> "पकाएँ"
        "janxu", "janchhu", "jaanchhu" -> "जान्छु"
        "gaye" -> "गएँ"
        "gayau" -> "गयौँ"
        "gayo" -> "गयो"
        "aaye" -> "आएँ"
        "aau" -> "आऊ"
        "aayo" -> "आयो"
        "auxa", "aauchha" -> "आउँछ"
        "aairaheko" -> "आइरहेको"
        "dukhi" -> "दुःखी"
        "hin", "heen" -> "हीन"
        "fulyo", "phulyo" -> "फुल्यो"
        "fulxa", "phulchha" -> "फुल्छ"
        "mala" -> "माला"
        "parnu" -> "पार्नु"
        "parxa_egg" -> "पार्छ"
        "tara" -> "तारा"
        "udayo" -> "उदायो"
        "udauxa" -> "उदाउँछ"
        "kiran" -> "किरण"
        "ujyalo" -> "उज्यालो"
        "bhayo" -> "भयो"
        "garnu" -> "गर्नु"
        "garxu", "garchhu" -> "गर्छु"
        "garyo" -> "गर्‍यो"
        "gareko" -> "गरेको"
        "hanyo" -> "हान्यो"
        "hannu" -> "हान्नु"
        "chalaunu" -> "चलाउनु"
        "aama", "ama" -> "आमा"
        "didi" -> "दिदी"
        "bahini" -> "बहिनी"
        "chhori", "xori" -> "छोरी"
        "shrimati" -> "श्रीमती"
        "keti" -> "केटी"
        "ramri" -> "राम्री"
        "sani" -> "सानी"
        "chhin" -> "छिन्"
        "thiin" -> "थिइन्"
        else -> ""
    }

    private val CURATED_TRIGRAMS: Map<Pair<String, String>, List<Pair<String, Double>>> = hashMapOf(
        ("म" to "घर") to listOf("जान्छु" to 12.0, "गएँ" to 10.0, "आएँ" to 8.0),
        ("म" to "पनि") to listOf("जान्छु" to 12.0, "आउँछु" to 10.0, "गर्छु" to 8.0),
        ("म" to "आज") to listOf("घर" to 11.0, "अफिस" to 9.0, "बजार" to 8.0),
        ("म" to "भोलि") to listOf("जान्छु" to 11.0, "आउँछु" to 9.5, "बिहान" to 8.5),
        ("मलाइ" to "चिसो") to listOf("पानी" to 13.0, "लाग्यो" to 10.0, "छ" to 7.0),
        ("मलाइ" to "तातो") to listOf("पानी" to 13.0, "चिया" to 10.5, "खाना" to 8.0),
        ("तपाइं" to "कस्तो") to listOf("हुनुहुन्छ" to 14.0, "छ" to 8.0, "लाग्यो" to 6.0),
        ("तपाइं" to "कहां") to listOf("हुनुहुन्छ" to 13.0, "जानुहुन्छ" to 10.5, "बस्नुहुन्छ" to 8.5),
        ("तिमि" to "कहां") to listOf("छौ" to 13.0, "जान्छौ" to 10.5, "गयौ" to 8.5),
        ("तिमि" to "कस्तो") to listOf("छौ" to 14.0, "लाग्यो" to 8.0, "छ" to 6.0),
        ("हामि" to "भोलि") to listOf("जान्छौँ" to 12.0, "भेटौँला" to 10.0, "बिहान" to 8.5),
        ("हामि" to "घर") to listOf("जान्छौँ" to 12.0, "गयौँ" to 10.0, "आउँछौँ" to 8.0),
        ("भोलि" to "एयरपोर्ट") to listOf("जान" to 13.0, "पुग्न" to 9.5, "जाने" to 8.0),
        ("एयरपोर्ट" to "जान") to listOf("पर्छ" to 13.0, "लागेको" to 10.0, "सक्छ" to 8.0),
        ("घर" to "जान") to listOf("पर्छ" to 12.5, "मन" to 11.0, "लाग्यो" to 9.0),
        ("चिसो" to "पानि") to listOf("पिउन" to 12.0, "खान" to 10.0, "छ" to 8.5),
        ("तातो" to "पानि") to listOf("पिउन" to 12.0, "खान" to 10.0, "छ" to 8.5),
        ("दुइ" to "जना") to listOf("मान्छे" to 12.0, "साथी" to 10.5, "आए" to 9.0),
        ("एक" to "जना") to listOf("मान्छे" to 12.0, "साथी" to 10.5, "व्यक्ति" to 9.0),
        ("सबै" to "जना") to listOf("आए" to 11.5, "मिलेर" to 10.5, "खुसी" to 8.5),
        ("खाना" to "खान") to listOf("मन" to 12.0, "जान्छु" to 10.0, "पर्छ" to 9.0),
        ("काम" to "गर्न") to listOf("पर्छ" to 13.0, "सकिन्छ" to 10.5, "मन" to 9.0),
        ("काम" to "पुरा") to listOf("भयो" to 13.0, "गर्न" to 10.5, "गरेँ" to 9.0),
        ("के" to "गर्दै") to listOf("हुनुहुन्छ" to 13.0, "छौ" to 11.0, "छ" to 9.0),
        ("के" to "खबर") to listOf("छ" to 14.0, "हो" to 9.0, "सुनाउनुहोस्" to 7.5),
        ("कस्तो" to "राम्रो") to listOf("छ" to 13.0, "दिन" to 10.5, "लाग्यो" to 9.0),
        ("आज" to "पानि") to listOf("पर्छ" to 12.5, "पर्‍यो" to 11.0, "पर्दै" to 9.5),
        ("आकासमा" to "जुन") to listOf("उदायो" to 12.0, "तारा" to 10.5, "लाग्यो" to 9.0),
        ("मेरो" to "नाम") to listOf("हो" to 11.0, "र" to 8.0, "पनि" to 7.0),
        ("धन्यबाद" to "तपाइंलाइ") to listOf("धेरै" to 11.0, "पनि" to 9.5, "हजुर" to 8.0),
    )

    private val CURATED_BIGRAMS: Map<String, List<Pair<String, Double>>> = hashMapOf(
        "चिसो" to listOf("पानी" to 9.5, "मौसम" to 8.5, "हावा" to 7.5),
        "तातो" to listOf("पानी" to 10.0, "चिया" to 9.0, "खाना" to 8.0),
        "पिउने" to listOf("पानी" to 11.0, "गिलास" to 7.0, "चिया" to 6.5),
        "सुद्ध" to listOf("पानी" to 10.0, "हावा" to 8.0, "नेपाली" to 7.0),
        "दुइ" to listOf("जना" to 10.0, "सय" to 8.5, "हजार" to 8.0),
        "एक" to listOf("जना" to 9.5, "दिन" to 9.0, "पटक" to 8.5),
        "तिन" to listOf("जना" to 9.5, "दिन" to 8.5, "वटा" to 8.0),
        "कति" to listOf("जना" to 9.5, "बजे" to 9.0, "पर्छ" to 8.5),
        "जान" to listOf("पर्छ" to 10.0, "लागेको" to 9.0, "सक्छ" to 8.5),
        "गर्न" to listOf("पर्छ" to 10.0, "सकिन्छ" to 9.0, "सक्छ" to 8.5),
        "खान" to listOf("मन" to 9.5, "पर्छ" to 9.0, "जान्छु" to 8.0),
        "बस्न" to listOf("पर्छ" to 9.5, "सकिन्छ" to 9.0, "मन" to 8.5),
        "नमस्ते" to listOf("कस्तो" to 9.5, "सञ्चै" to 9.0, "हजुर" to 8.0),
        "कस्तो" to listOf("छ" to 10.0, "हुनुहुन्छ" to 9.5, "राम्रो" to 8.5),
        "के" to listOf("छ" to 10.0, "हो" to 9.5, "भयो" to 8.5),
        "तपाइं" to listOf("कस्तो" to 9.5, "पनि" to 8.5, "आफ्नो" to 8.0),
        "भोलि" to listOf("बिहान" to 9.5, "नै" to 8.5, "भेटौँला" to 8.0),
        "रातो" to listOf("फूल" to 9.5, "रङ" to 8.0, "टीका" to 7.5),
        "आकासमा" to listOf("जून" to 9.5, "तारा" to 9.0, "बादल" to 8.5),
    )

    fun isValidNextWord(w: String): Boolean {
        if (w.isEmpty() || w in NEXT_WORD_BLOCK_JOIN) return false
        for (c in w) {
            val ok = (c in '\u0900'..'\u0963') ||
                (c in '\u0971'..'\u097F') ||
                c == '\u200c' ||
                c == '\u200d'
            if (!ok) return false
        }
        if (w.length == 1 && w !in VALID_SINGLE_CHAR_WORDS) return false
        if (w.endsWith('्') && w.length <= 2) return false
        return true
    }

    private fun isQuantifier(tok: String): Boolean {
        if (tok.isEmpty()) return false
        if (tok in QUANTIFIER_WORDS) return true
        for (c in tok) {
            if (c in '0'..'9' || c in '\u0966'..'\u096F') return true
        }
        return tok.length >= 4 && (tok.endsWith("वटा") || tok.endsWith("ओटा") || tok.endsWith("टा"))
    }

    private fun isVerbFrameLeft(prev1: String, left: List<String>): Boolean {
        if (prev1.isEmpty()) return false
        if (prev1 in JANA_VERB_FRAME_LEFT) return true
        if (prev1.length >= 3 && VERB_FRAME_SUFFIXES.any { prev1.endsWith(it) }) return true
        return left.any { it in JANA_VERB_FRAME_LEFT }
    }

    private fun resolveRightContext(rightContext: String?): String {
        val raw = rightContext?.trim() ?: return ""
        if (raw.isEmpty()) return ""
        val sp = raw.indexOfFirst { it.isWhitespace() }
        val tok = if (sp >= 0) raw.substring(0, sp) else raw
        var allAscii = true
        for (c in tok) {
            if (c.code > 0x7F) {
                allAscii = false
                break
            }
        }
        return if (allAscii) romanLookaheadToDev(tok.lowercase()) else tok
    }

    internal fun ruleDelta(
        cand: String,
        candSet: Set<String>,
        prev1: String,
        left: List<String>,
        nxt: String,
    ): Double {
        var delta = 0.0
        val leftHasQuant = isQuantifier(prev1)
        val leftVerbFrame = isVerbFrameLeft(prev1, left)
        val last2Start = max(0, left.size - 2)
        val last3Start = max(0, left.size - 3)

        fun anyInLast2(set: Set<String>): Boolean {
            for (i in last2Start until left.size) if (left[i] in set) return true
            return false
        }

        fun anyInLast3(set: Set<String>): Boolean {
            for (i in last3Start until left.size) if (left[i] in set) return true
            return false
        }

        if (cand == "जान" || cand == "जना") {
            if (leftHasQuant) {
                delta += if (cand == "जना") 4.5 else -2.5
            } else if (nxt in JANA_MODAL_NEXT) {
                delta += if (cand == "जान") 4.5 else -3.0
            } else if (leftVerbFrame) {
                delta += if (cand == "जान") 3.0 else -2.0
            }
        }
        if (cand == "पानी" || cand == "पनि") {
            val waterLeft = prev1 in PANI_LEFT_TRIGGERS || anyInLast2(PANI_LEFT_TRIGGERS)
            val waterRight = nxt in PANI_RIGHT_TRIGGERS
            if (waterLeft || waterRight) {
                delta += if (cand == "पानी") 4.5 else -2.0
            } else if (prev1 in PANI_GENERAL_SUBJ) {
                delta += if (cand == "पनि") 1.8 else -0.5
            }
        }
        if ((cand == "दिन" || cand == "दीन") &&
            (prev1 in DEEN_CONTEXT || nxt in DEEN_CONTEXT || anyInLast2(DEEN_CONTEXT))
        ) {
            delta += if (cand == "दीन") 12.0 else -2.0
        }
        if (cand == "फुल" || cand == "फूल") {
            val eggCtx = prev1 in EGG_LEFT || nxt in EGG_RIGHT || anyInLast2(EGG_LEFT)
            val flowerCtx = prev1 in FLOWER_CONTEXT || nxt in FLOWER_CONTEXT || anyInLast2(FLOWER_CONTEXT)
            if (eggCtx && !flowerCtx) {
                delta += if (cand == "फुल") 4.0 else -2.0
            } else if (flowerCtx && !eggCtx) {
                delta += if (cand == "फूल") 4.0 else -2.0
            }
        }
        if ((cand == "जुन" || cand == "जून") &&
            (prev1 in MOON_CONTEXT || nxt in MOON_CONTEXT || anyInLast2(MOON_CONTEXT))
        ) {
            delta += if (cand == "जून") 6.5 else -2.0
        }
        if ((cand == "पूरा" || cand == "पुरा") &&
            (prev1 in PURA_COMPLETE_LEFT || nxt in PURA_COMPLETE_RIGHT || anyInLast2(PURA_COMPLETE_LEFT))
        ) {
            delta += if (cand == "पूरा") 3.5 else -1.5
        }
        if ((cand == "तिर" || cand == "तीर") &&
            (prev1 in ARROW_BANK_CONTEXT || nxt in ARROW_BANK_CONTEXT || anyInLast3(ARROW_BANK_CONTEXT))
        ) {
            delta += if (cand == "तीर") 5.0 else -2.0
        }
        if (cand == "कि" || cand == "की") {
            if (nxt in KI_FEM_NEXT && prev1.isNotEmpty() && prev1 !in KI_NON_POSS_PREV) {
                delta += if (cand == "की") 4.5 else -2.0
            } else if (nxt.isNotEmpty() && nxt !in KI_FEM_NEXT && prev1 in KI_NON_POSS_PREV && cand == "कि") {
                delta += 1.5
            }
        }
        if (cand == "गर्न" || cand == "गर्ना") {
            if (cand == "गर्न" && (nxt in JANA_MODAL_NEXT || prev1.isNotEmpty())) {
                delta += 2.0
            } else if (cand == "गर्ना") {
                delta -= 3.5
            }
        }
        if (cand == "खान" || cand == "खाना" || cand == "खना") {
            if (cand == "खना") {
                delta -= 4.5
            } else if (nxt in JANA_MODAL_NEXT || nxt in KHAN_EXTRA_NEXT) {
                delta += if (cand == "खान") 7.5 else -2.0
            } else if ((prev1 in KHANA_NOUN_LEFT || nxt in KHANA_NOUN_RIGHT) && cand == "खाना") {
                delta += 3.0
            }
        }
        if (cand == "बस्न" || cand == "बास्ना" || cand == "बासना" || cand == "वासना") {
            val aromaCtx = prev1 in BASNA_AROMA_LEFT || nxt in BASNA_AROMA_RIGHT || anyInLast2(BASNA_AROMA_LEFT)
            if (aromaCtx) {
                delta += when (cand) {
                    "बास्ना" -> 5.0
                    "बासना" -> 3.5
                    else -> -2.0
                }
            } else if (nxt in JANA_MODAL_NEXT) {
                delta += if (cand == "बस्न") 3.0 else -1.5
            }
        }
        if ((cand == "कता" || cand == "कथा") && "कता" in candSet && "कथा" in candSet) {
            val whereRight = nxt in KATA_WHERE_RIGHT
            val storyCtx = prev1 in KATHA_STORY_CTX || nxt in KATHA_STORY_CTX || anyInLast2(KATHA_STORY_CTX)
            if (whereRight && !storyCtx) {
                delta += if (cand == "कता") 4.5 else -2.0
            } else if (storyCtx && !whereRight) {
                delta += if (cand == "कथा") 3.5 else -1.5
            }
        }
        if (cand == "कम" || cand == "काम") {
            val lessLeft = prev1 in KAM_LESS_LEFT || anyInLast2(KAM_LESS_LEFT)
            val lessRight = nxt in KAM_LESS_RIGHT
            val workLeft = prev1 in KAAM_WORK_LEFT || anyInLast2(KAAM_WORK_LEFT)
            val workRight = nxt in KAAM_WORK_RIGHT
            if (lessLeft && lessRight && !workLeft && !workRight) {
                delta += if (cand == "कम") 6.5 else -3.0
            } else if ((workLeft || workRight) && !(lessLeft && lessRight)) {
                delta += if (cand == "काम") 3.0 else -1.5
            }
        }
        for ((p3, p1) in PAST_3P_PLURAL_PAIRS) {
            if ((cand == p3 || cand == p1) && p3 in candSet && p1 in candSet) {
                var subjIs1s = false
                var subjIs3p = false
                for (i in left.indices.reversed()) {
                    val w = left[i]
                    if (w in SUBJ_1S) { subjIs1s = true; break }
                    if (w in SUBJ_3P || w == "जना" || w == "मान्छे" || w == "साथी" ||
                        (w.length >= 5 && (w.endsWith("हरू") || w.endsWith("हरु")))
                    ) {
                        subjIs3p = true; break
                    }
                }
                if (subjIs3p) {
                    delta += if (cand == p3) 3.5 else -2.5
                } else if (subjIs1s) {
                    delta += if (cand == p1) 2.5 else -1.5
                }
            }
        }
        if (cand in COPULA_SET) {
            var copCnt = 0
            for (c in COPULA_SET) if (c in candSet) copCnt++
            if (copCnt >= 2) {
                var subj: String? = null
                for (i in left.indices.reversed()) {
                    val w = left[i]
                    if (w in SUBJ_1S) { subj = "1s"; break }
                    if (w in SUBJ_2) { subj = "2"; break }
                    if (w in SUBJ_1P) { subj = "1p"; break }
                    if (w in SUBJ_3P || (w.length >= 5 && (w.endsWith("हरू") || w.endsWith("हरु")))) {
                        subj = "3p"; break
                    }
                }
                when {
                    subj == "1s" && cand == "छु" -> delta += 1.8
                    subj == "2" && cand == "छौ" -> delta += 1.8
                    subj == "1p" && (cand == "छौँ" || cand == "छौं") -> delta += 1.8
                    subj == "3p" && cand == "छन्" -> delta += 1.8
                }
            }
        }
        return delta
    }

    /**
     * Fast IME-time contextual reranker over `(word, score)` candidates.
     * Exact no-op when both [leftContext] and [rightContext] are empty or fewer than 2 candidates exist.
     */
    fun rerankCandidates(
        cands: List<Pair<String, Double>>,
        leftContext: List<String>,
        rightContext: String? = null,
        roman: String? = null,
        lm: BigramScoreSource? = null,
        ctxTable: Ctx1Table? = null,
    ): List<Pair<String, Double>> {
        val leftTrimmed = ArrayList<String>(leftContext.size)
        for (s in leftContext) {
            val t = s.trim()
            if (t.isNotEmpty()) leftTrimmed.add(t)
        }
        val left = if (leftTrimmed.size > 4) leftTrimmed.subList(leftTrimmed.size - 4, leftTrimmed.size) else leftTrimmed
        val nxt = resolveRightContext(rightContext)
        if (cands.size < 2 || (left.isEmpty() && nxt.isEmpty())) {
            return cands
        }

        val prev1 = if (left.isNotEmpty()) left[left.size - 1] else ""
        val prev2 = if (left.size >= 2) left[left.size - 2] else ""
        val romanL = roman?.lowercase() ?: ""

        val work = ArrayList<Pair<String, Double>>(cands.size + 1)
        work.addAll(cands)
        val topSc = work[0].second
        fun hasWord(w: String): Boolean = work.any { it.first == w }

        if ((romanL == "din" || romanL == "deen") && hasWord("दिन") && !hasWord("दीन")) {
            val last2Start = max(0, left.size - 2)
            var deenHit = prev1 in DEEN_CONTEXT || nxt in DEEN_CONTEXT
            if (!deenHit) {
                for (i in last2Start until left.size) {
                    if (left[i] in DEEN_CONTEXT) { deenHit = true; break }
                }
            }
            if (deenHit) {
                work.add("दीन" to (topSc - 9.5))
            }
        } else if ((romanL == "basna" || romanL == "baasna") &&
            hasWord("बस्न") &&
            !hasWord("बास्ना") &&
            (prev1 in BASNA_AROMA_LEFT || nxt in BASNA_AROMA_RIGHT)
        ) {
            work.add("बास्ना" to (topSc - 2.5))
        }

        val candSet = HashSet<String>(work.size * 2)
        for ((w, _) in work) candSet.add(w)

        val triBoost = HashMap<String, Double>()
        if (prev2.isNotEmpty() && prev1.isNotEmpty()) {
            val sk2 = lmSkel(prev2)
            val sk1 = lmSkel(prev1)
            CURATED_TRIGRAMS[sk2 to sk1]?.forEach { (w, _) ->
                triBoost[w] = 0.85
            }
            ctxTable?.lookupTrigram(prev2, prev1)?.forEach { (w, q) ->
                val b = 0.75 * (q.toDouble() / 65535.0)
                val old = triBoost[w] ?: 0.0
                if (b > old) triBoost[w] = b
            }
        }

        data class Scored(val adj: Double, val idx: Int, val word: String)
        val scored = ArrayList<Scored>(work.size)
        for (idx in work.indices) {
            val (w, sc) = work[idx]
            var adj = sc + ruleDelta(w, candSet, prev1, left, nxt)
            triBoost[w]?.let { adj += it }
            if (lm != null) {
                if (prev1.isNotEmpty()) adj += 0.35 * lm.lp(prev1, w, 0.85)
                if (nxt.isNotEmpty()) adj += 0.30 * lm.lp(w, nxt, 0.85)
            }
            if ((romanL == "kti" && w == "केटी") || (romanL == "kta" && w == "केटा")) {
                adj += 2.5
            }
            scored.add(Scored(adj, idx, w))
        }
        scored.sortWith(Comparator { a, b ->
            val cmp = b.adj.compareTo(a.adj)
            if (cmp != 0) cmp else a.idx.compareTo(b.idx)
        })
        return scored.map { it.word to it.adj }
    }

    /**
     * 1-word retrospective disambiguation: when a newly committed [nextWord] strongly disambiguates
     * an auto-committed previous word (e.g., `जना` -> `जान` before `पर्छ`, `पनि` -> `पानी` before `पर्‍यो`,
     * `खाना` -> `खान` before `पर्छ`), returns the disambiguated word; otherwise returns `null`.
     *
     * Callers MUST only invoke this when the previous word was auto-committed (never on explicit user picks).
     */
    fun rerankPreviousWord(
        prevCommitted: String,
        prevBaseCandidates: List<Pair<String, Double>>,
        prevLeftContext: List<String>,
        prevRoman: String?,
        nextWord: String,
        lm: BigramScoreSource? = null,
        ctxTable: Ctx1Table? = null,
    ): String? {
        if (prevCommitted.isEmpty() || nextWord.isBlank() || prevBaseCandidates.size < 2) return null
        val reranked = rerankCandidates(
            cands = prevBaseCandidates,
            leftContext = prevLeftContext,
            rightContext = nextWord,
            roman = prevRoman,
            lm = lm,
            ctxTable = ctxTable,
        )
        val best = reranked.firstOrNull()?.first ?: return null
        return if (best != prevCommitted) best else null
    }

    /** Extract up to [maxWords] trimmed Devanagari/word tokens from [leftText] before the caret. */
    fun extractLeftWords(leftText: String, maxWords: Int = 4): List<String> {
        if (leftText.isBlank()) return emptyList()
        val tail = if (leftText.length > 160) leftText.substring(leftText.length - 160) else leftText
        // Stop at the last sentence boundary.
        var start = 0
        for (i in tail.indices.reversed()) {
            val c = tail[i]
            if (c == '\n' || c == '।' || c == '.' || c == '!' || c == '?' || c == ';' || c == ',') {
                start = i + 1
                break
            }
        }
        val slice = tail.substring(start).trim()
        if (slice.isEmpty()) return emptyList()
        val parts = slice.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return if (parts.size > maxWords) parts.subList(parts.size - maxWords, parts.size) else parts
    }

    internal fun curatedTrigramsFor(sk2: String, sk1: String): List<Pair<String, Double>> =
        CURATED_TRIGRAMS[sk2 to sk1] ?: emptyList()

    internal fun curatedBigramsFor(sk1: String): List<Pair<String, Double>> =
        CURATED_BIGRAMS[sk1] ?: emptyList()
}

/** Optional skeleton-bigram LM interface (for CompactLM / BiGramModel interoperability). */
interface BigramScoreSource {
    fun lp(prev: String?, curr: String, alpha: Double = 0.85): Double
    fun bigramsFor(prevSkel: String): List<Pair<String, Double>>
}

/**
 * Zero-copy binary context table (`CTX1`) mirroring `context_rerank.rs::Ctx1Table`.
 */
class Ctx1Table private constructor(
    private val buf: ByteArray,
    private val nVocab: Int,
    private val nUni: Int,
    private val nBi: Int,
    private val vocabOff: Int,
    private val uniOff: Int,
    private val biOff: Int,
    private val recsOff: Int,
    private val poolOff: Int,
) {
    private fun u16At(o: Int): Int =
        (buf[o].toInt() and 0xFF) or ((buf[o + 1].toInt() and 0xFF) shl 8)

    private fun u32At(o: Int): Int =
        (buf[o].toInt() and 0xFF) or
            ((buf[o + 1].toInt() and 0xFF) shl 8) or
            ((buf[o + 2].toInt() and 0xFF) shl 16) or
            ((buf[o + 3].toInt() and 0xFF) shl 24)

    private fun vocabWord(wid: Int): String {
        if (wid < 0 || wid >= nVocab) return ""
        val base = vocabOff + wid * 6
        val off = u32At(base)
        val ln = u16At(base + 4)
        val start = poolOff + off
        if (start < 0 || start + ln > buf.size) return ""
        return String(buf, start, ln, Charsets.UTF_8)
    }

    private fun compareSlice(start: Int, len: Int, keyBytes: ByteArray): Int {
        val minLen = minOf(len, keyBytes.size)
        for (i in 0 until minLen) {
            val a = buf[start + i].toInt() and 0xFF
            val b = keyBytes[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return len - keyBytes.size
    }

    private fun bsearch(tableOff: Int, count: Int, keyBytes: ByteArray): List<Pair<String, Int>> {
        if (count == 0) return emptyList()
        var lo = 0
        var hi = count
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val base = tableOff + mid * 12
            val koff = u32At(base)
            val kln = u16At(base + 4)
            val cmp = compareSlice(poolOff + koff, kln, keyBytes)
            when {
                cmp == 0 -> {
                    val roff = u32At(base + 6)
                    val rcnt = buf[base + 10].toInt() and 0xFF
                    val out = ArrayList<Pair<String, Int>>(rcnt)
                    for (i in 0 until rcnt) {
                        val rb = recsOff + roff + i * 6
                        val wid = u32At(rb)
                        val q = u16At(rb + 4)
                        out.add(vocabWord(wid) to q)
                    }
                    return out
                }
                cmp < 0 -> lo = mid + 1
                else -> hi = mid
            }
        }
        return emptyList()
    }

    fun lookupBigram(prev1: String): List<Pair<String, Int>> {
        if (prev1.isEmpty() || nUni == 0) return emptyList()
        val sk = ContextualReranker.lmSkel(prev1)
        return bsearch(uniOff, nUni, sk.toByteArray(Charsets.UTF_8))
    }

    fun lookupTrigram(prev2: String, prev1: String): List<Pair<String, Int>> {
        if (prev2.isEmpty() || prev1.isEmpty() || nBi == 0) return emptyList()
        val key = "${ContextualReranker.lmSkel(prev2)}\t${ContextualReranker.lmSkel(prev1)}"
        return bsearch(biOff, nBi, key.toByteArray(Charsets.UTF_8))
    }

    companion object {
        fun fromBytes(buf: ByteArray): Ctx1Table {
            require(
                buf.size >= 40 &&
                    buf[0] == 'C'.code.toByte() &&
                    buf[1] == 'T'.code.toByte() &&
                    buf[2] == 'X'.code.toByte() &&
                    buf[3] == '1'.code.toByte(),
            ) { "Invalid CTX1 magic" }
            fun u16(o: Int) = (buf[o].toInt() and 0xFF) or ((buf[o + 1].toInt() and 0xFF) shl 8)
            fun u32(o: Int) = (buf[o].toInt() and 0xFF) or
                ((buf[o + 1].toInt() and 0xFF) shl 8) or
                ((buf[o + 2].toInt() and 0xFF) shl 16) or
                ((buf[o + 3].toInt() and 0xFF) shl 24)
            val ver = u16(4)
            require(ver == ContextualReranker.CTX1_VERSION) { "Unsupported CTX1 version: $ver" }
            val nVocab = u32(8)
            val nUni = u32(12)
            val nBi = u32(16)
            val vocabOff = u32(20)
            val uniOff = u32(24)
            val biOff = u32(28)
            val recsOff = u32(32)
            val poolOff = u32(36)
            require(
                40 <= vocabOff &&
                    vocabOff <= uniOff &&
                    uniOff <= biOff &&
                    biOff <= recsOff &&
                    recsOff <= poolOff &&
                    poolOff <= buf.size,
            ) { "Corrupt CTX1 section offsets" }
            return Ctx1Table(buf, nVocab, nUni, nBi, vocabOff, uniOff, biOff, recsOff, poolOff)
        }

        fun serialize(
            unigramNext: Map<String, List<Pair<String, Double>>>,
            trigramNext: Map<Pair<String, String>, List<Pair<String, Double>>>? = null,
            maxPerKey: Int = 8,
        ): ByteArray {
            val vocabId = HashMap<String, Int>()
            val vocabList = ArrayList<String>()
            fun intern(w: String): Int = vocabId.getOrPut(w) {
                val id = vocabList.size
                vocabList.add(w)
                id
            }

            fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
                val m = minOf(a.size, b.size)
                for (i in 0 until m) {
                    val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                    if (d != 0) return d
                }
                return a.size - b.size
            }

            val uniItems = ArrayList<Pair<ByteArray, List<Pair<Int, Int>>>>()
            for ((k, vals) in unigramNext) {
                if (k.isEmpty() || vals.isEmpty()) continue
                val top = vals.sortedWith(Comparator { a, b ->
                    val c = b.second.compareTo(a.second)
                    if (c != 0) c else a.first.compareTo(b.first)
                }).take(maxPerKey)
                val mx = top.maxOfOrNull { it.second } ?: 0.0
                val scale = if (mx > 0.0) 65535.0 / mx else 1.0
                val recs = top.map { (w, v) -> intern(w) to (v * scale).roundToInt().coerceIn(1, 65535) }
                uniItems.add(k.toByteArray(Charsets.UTF_8) to recs)
            }
            uniItems.sortWith { a, b -> compareUnsigned(a.first, b.first) }

            val biItems = ArrayList<Pair<ByteArray, List<Pair<Int, Int>>>>()
            if (trigramNext != null) {
                for ((pair, vals) in trigramNext) {
                    if (pair.first.isEmpty() || pair.second.isEmpty() || vals.isEmpty()) continue
                    val top = vals.sortedWith(Comparator { a, b ->
                        val c = b.second.compareTo(a.second)
                        if (c != 0) c else a.first.compareTo(b.first)
                    }).take(maxPerKey)
                    val mx = top.maxOfOrNull { it.second } ?: 0.0
                    val scale = if (mx > 0.0) 65535.0 / mx else 1.0
                    val recs = top.map { (w, v) -> intern(w) to (v * scale).roundToInt().coerceIn(1, 65535) }
                    biItems.add("${pair.first}\t${pair.second}".toByteArray(Charsets.UTF_8) to recs)
                }
            }
            biItems.sortWith { a, b -> compareUnsigned(a.first, b.first) }

            val pool = ByteArrayOutputStream()
            fun pushPool(bytes: ByteArray): Pair<Int, Int> {
                val off = pool.size()
                pool.write(bytes)
                return off to bytes.size
            }
            val vocabSpans = vocabList.map { pushPool(it.toByteArray(Charsets.UTF_8)) }
            val uniKeySpans = uniItems.map { pushPool(it.first) }
            val biKeySpans = biItems.map { pushPool(it.first) }

            val recsBuf = ByteArrayOutputStream()
            fun ByteArrayOutputStream.writeU16(v: Int) {
                write(v and 0xFF)
                write((v ushr 8) and 0xFF)
            }
            fun ByteArrayOutputStream.writeU32(v: Int) {
                write(v and 0xFF)
                write((v ushr 8) and 0xFF)
                write((v ushr 16) and 0xFF)
                write((v ushr 24) and 0xFF)
            }

            val uniRecSpans = uniItems.map { (_, recs) ->
                val off = recsBuf.size()
                for ((wid, q) in recs) {
                    recsBuf.writeU32(wid)
                    recsBuf.writeU16(q)
                }
                off to recs.size
            }
            val biRecSpans = biItems.map { (_, recs) ->
                val off = recsBuf.size()
                for ((wid, q) in recs) {
                    recsBuf.writeU32(wid)
                    recsBuf.writeU16(q)
                }
                off to recs.size
            }

            val vocabOff = 40
            val uniOff = vocabOff + vocabSpans.size * 6
            val biOff = uniOff + uniItems.size * 12
            val recsOff = biOff + biItems.size * 12
            val poolOff = recsOff + recsBuf.size()

            val out = ByteArrayOutputStream(poolOff + pool.size())
            out.write('C'.code); out.write('T'.code); out.write('X'.code); out.write('1'.code)
            out.writeU16(ContextualReranker.CTX1_VERSION)
            out.writeU16(0)
            out.writeU32(vocabSpans.size)
            out.writeU32(uniItems.size)
            out.writeU32(biItems.size)
            out.writeU32(vocabOff)
            out.writeU32(uniOff)
            out.writeU32(biOff)
            out.writeU32(recsOff)
            out.writeU32(poolOff)

            for ((off, ln) in vocabSpans) {
                out.writeU32(off)
                out.writeU16(ln)
            }
            for (i in uniItems.indices) {
                val (koff, kln) = uniKeySpans[i]
                val (roff, rcnt) = uniRecSpans[i]
                out.writeU32(koff); out.writeU16(kln); out.writeU32(roff); out.write(rcnt); out.write(0)
            }
            for (i in biItems.indices) {
                val (koff, kln) = biKeySpans[i]
                val (roff, rcnt) = biRecSpans[i]
                out.writeU32(koff); out.writeU16(kln); out.writeU32(roff); out.write(rcnt); out.write(0)
            }
            out.write(recsBuf.toByteArray())
            out.write(pool.toByteArray())
            return out.toByteArray()
        }
    }
}

/**
 * Top-3 spacebar next-word predictor mirroring `context_rerank.rs::NextWordPredictor`.
 *
 * Lazily builds the skeleton-to-surface map ONLY when an external [BigramScoreSource] is queried,
 * keeping cold-start and memory overhead at zero when using curated tables + [Ctx1Table].
 */
class NextWordPredictor(private val lex: TlmLexiconLookup? = null) {
    @Volatile
    private var skelSurface: HashMap<String, String>? = null
    private val bigramCache = HashMap<String, List<Pair<String, Double>>>()

    private fun getSkelSurface(): HashMap<String, String> {
        skelSurface?.let { return it }
        synchronized(this) {
            skelSurface?.let { return it }
            val best = HashMap<String, Pair<String, Long>>()
            lex?.forEachHighFreq(minFreq = 50) { rawW, freq ->
                val w = ContextualReranker.academyNorm(rawW)
                if (!ContextualReranker.isValidNextWord(w)) return@forEachHighFreq
                val sk = ContextualReranker.lmSkel(w)
                val effFreq = freq.toLong() + if (w != rawW) 1L else 0L
                val cur = best[sk]
                if (cur == null || effFreq > cur.second || (effFreq == cur.second && w < cur.first)) {
                    best[sk] = w to effFreq
                }
            }
            val map = HashMap<String, String>(best.size)
            for ((k, v) in best) map[k] = v.first
            skelSurface = map
            return map
        }
    }

    private fun lmBigramsForSkel(lm: BigramScoreSource, prevSk: String): List<Pair<String, Double>> {
        synchronized(bigramCache) {
            bigramCache[prevSk]?.let { return it }
        }
        val surface = getSkelSurface()
        val out = ArrayList<Pair<String, Double>>()
        val items = lm.bigramsFor(prevSk)
        if (items.isNotEmpty()) {
            val seen = HashSet<String>()
            for ((nsk, cnt) in items) {
                val surf = surface[nsk] ?: run {
                    val cand = ContextualReranker.academyNorm(nsk)
                    if (ContextualReranker.isValidNextWord(cand)) cand else null
                }
                if (surf != null && ContextualReranker.isValidNextWord(surf) && seen.add(surf)) {
                    out.add(surf to ln(cnt + 1.0))
                    if (out.size >= 12) break
                }
            }
        }
        synchronized(bigramCache) {
            if (bigramCache.size > 4096) bigramCache.clear()
            bigramCache[prevSk] = out
        }
        return out
    }

    fun predictNext(
        leftContext: List<String>,
        limit: Int = 3,
        lm: BigramScoreSource? = null,
        ctxTable: Ctx1Table? = null,
    ): List<String> {
        val k = max(1, limit)
        val left = ArrayList<String>(leftContext.size)
        for (s in leftContext) {
            val t = s.trim()
            if (t.isNotEmpty()) left.add(t)
        }
        if (left.isEmpty()) {
            return ContextualReranker.DEFAULT_STARTERS.take(k)
        }

        val prev1 = left[left.size - 1]
        val prev2 = if (left.size >= 2) left[left.size - 2] else ""
        val sk1 = ContextualReranker.lmSkel(prev1)
        val sk2 = if (prev2.isNotEmpty()) ContextualReranker.lmSkel(prev2) else ""

        val scores = HashMap<String, Double>()
        fun addCand(rawW: String, sc: Double) {
            val w = ContextualReranker.academyNorm(rawW)
            if (!ContextualReranker.isValidNextWord(w) || w == prev1) return
            scores[w] = (scores[w] ?: 0.0) + sc
        }

        if (sk2.isNotEmpty()) {
            for ((w, sc) in ContextualReranker.curatedTrigramsFor(sk2, sk1)) {
                addCand(w, 3.0 * sc)
            }
            ctxTable?.lookupTrigram(prev2, prev1)?.forEach { (w, q) ->
                addCand(w, 25.0 * (q.toDouble() / 65535.0))
            }
        }

        for ((w, sc) in ContextualReranker.curatedBigramsFor(sk1)) {
            addCand(w, 2.0 * sc)
        }

        if (ctxTable != null) {
            ctxTable.lookupBigram(prev1).forEach { (w, q) ->
                addCand(w, 12.0 * (q.toDouble() / 65535.0))
            }
        } else if (lm != null) {
            for ((w, sc) in lmBigramsForSkel(lm, sk1)) {
                addCand(w, sc)
            }
        }

        val ranked = scores.entries.sortedWith(Comparator { a, b ->
            val cmp = b.value.compareTo(a.value)
            if (cmp != 0) cmp else a.key.compareTo(b.key)
        })
        val out = ArrayList<String>(k)
        for (i in 0 until minOf(k, ranked.size)) {
            out.add(ranked[i].key)
        }
        if (out.size < k) {
            for (fb in ContextualReranker.DEFAULT_FALLBACK_NEXT) {
                if (fb != prev1 && fb !in out) {
                    out.add(fb)
                    if (out.size >= k) break
                }
            }
        }
        return out
    }
}
