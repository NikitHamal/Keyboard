package np.com.nepalikeyboard

import np.com.nepalikeyboard.asr.AsrDownloadException
import np.com.nepalikeyboard.data.AppLanguage
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.keyboard.voiceErrorMessageRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationAndCopyTest {

    private data class StringEntry(
        val name: String,
        val value: String,
        val translatable: Boolean,
    )

    @Test
    fun nepaliStrings_coverAllTranslatableEnglishKeysWithMatchingPlaceholders() {
        val enEntries = parseStrings(resolveResFile("values/strings.xml"))
        val neEntries = parseStrings(resolveResFile("values-ne/strings.xml"))

        val enByName = enEntries.associateBy { it.name }
        val neByName = neEntries.associateBy { it.name }

        val translatableEn = enEntries.filter { it.translatable }.map { it.name }.toSet()
        val missingInNe = translatableEn - neByName.keys
        assertTrue("Missing Nepali translations: $missingInNe", missingInNe.isEmpty())

        val extraInNe = neByName.keys - enByName.keys
        assertTrue("Extra keys in values-ne/strings.xml: $extraInNe", extraInNe.isEmpty())

        val nonTranslatableTranslated = neByName.keys.filter { enByName[it]?.translatable == false }
        assertTrue(
            "Non-translatable keys should not be duplicated in values-ne/strings.xml: $nonTranslatableTranslated",
            nonTranslatableTranslated.isEmpty(),
        )

        val placeholderRegex = Regex("%\\d+\\$[sd]|%%")
        for (name in translatableEn) {
            val enVal = enByName.getValue(name).value
            val neVal = neByName.getValue(name).value
            assertTrue("Nepali string '$name' must not be blank", neVal.isNotBlank())
            val enPlaceholders = placeholderRegex.findAll(enVal).map { it.value }.toList().sorted()
            val nePlaceholders = placeholderRegex.findAll(neVal).map { it.value }.toList().sorted()
            assertEquals(
                "Format placeholders mismatch for key '$name'",
                enPlaceholders,
                nePlaceholders,
            )
        }
    }

    @Test
    fun userFacingStrings_containZeroInternalCodenamesJargonOrStalePaths() {
        val forbiddenTerms = listOf(
            "Shrota Swara",
            "TinyLM",
            "Ensemble",
            "v8 Compact",
            "padayog",
            "More > Crash log",
        )
        val forbiddenAcronyms = listOf(
            Regex("\\bAED\\b"),
        )
        val files = listOf(
            resolveResFile("values/strings.xml"),
            resolveResFile("values-ne/strings.xml"),
        )
        for (file in files) {
            val entries = parseStrings(file)
            for (entry in entries) {
                for (term in forbiddenTerms) {
                    assertFalse(
                        "Forbidden term '$term' found in ${file.path} key '${entry.name}': ${entry.value}",
                        entry.value.contains(term, ignoreCase = true),
                    )
                }
                for (pattern in forbiddenAcronyms) {
                    assertFalse(
                        "Forbidden acronym '${pattern.pattern}' found in ${file.path} key '${entry.name}': ${entry.value}",
                        pattern.containsMatchIn(entry.value),
                    )
                }
            }
        }
    }

    @Test
    fun appLanguage_fromLanguageTag_mapsExpectedLocales() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag(""))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromLanguageTag("en"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromLanguageTag("en-US"))
        assertEquals(AppLanguage.NEPALI, AppLanguage.fromLanguageTag("ne"))
        assertEquals(AppLanguage.NEPALI, AppLanguage.fromLanguageTag("ne-NP"))
        assertEquals(AppLanguage.NEPALI, AppLanguage.fromLanguageTag("ne_NP"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag("fr-FR"))
    }

    @Test
    fun voiceErrorMessageRes_mapsEveryErrorCodeToDedicatedResource() {
        val fallbackRes = voiceErrorMessageRes(null)
        for (code in VoiceErrorCode.entries) {
            val mapped = voiceErrorMessageRes(code)
            assertNotEquals("Error code $code must map to a specific string resource", fallbackRes, mapped)
        }
    }

    @Test
    fun asrDownloadException_carriesTypedErrorCode() {
        val httpError = AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
            httpStatusCode = 503,
            message = "Download failed (HTTP 503)",
        )
        assertEquals(VoiceErrorCode.DOWNLOAD_HTTP_ERROR, httpError.errorCode)
        assertEquals(503, httpError.httpStatusCode)

        val integrityError = AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
            message = "Downloaded model failed integrity check",
        )
        assertEquals(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, integrityError.errorCode)
    }

    private fun resolveResFile(relativePath: String): File {
        val candidates = listOf(
            File("src/main/res/$relativePath"),
            File("app/src/main/res/$relativePath"),
        )
        return candidates.first { it.isFile }
    }

    private fun parseStrings(file: File): List<StringEntry> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val result = ArrayList<StringEntry>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            val translatable = el.getAttribute("translatable") != "false"
            result.add(StringEntry(name = name, value = el.textContent, translatable = translatable))
        }
        return result
    }
}
