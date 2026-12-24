package np.com.nepalikeyboard.data

import android.os.Build
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.keyboard.formatClipboardChipPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardGatingTest {

    @Test
    fun sensitiveExtraKeyMatchesCompatKeyAcrossMinAndTargetSdks() {
        for (sdk in 26..32) {
            assertEquals(
                "API $sdk should use compat IS_SENSITIVE key",
                ClipboardRepository.EXTRA_IS_SENSITIVE_COMPAT,
                ClipboardRepository.sensitiveExtraKey(sdk),
            )
        }
        for (sdk in Build.VERSION_CODES.TIRAMISU..35) {
            assertEquals(
                "API $sdk should use EXTRA_IS_SENSITIVE key",
                "android.content.extra.IS_SENSITIVE",
                ClipboardRepository.sensitiveExtraKey(sdk),
            )
        }
    }

    @Test
    fun nullClipDescriptionIsNotSensitive() {
        assertFalse(ClipboardRepository.isSensitiveDescription(null))
    }

    @Test
    fun observationRequiresVisibleEnabledAndNonSensitiveEditor() {
        assertTrue(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = true,
                editorSensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = false,
                clipboardEnabled = true,
                editorSensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = false,
                editorSensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = true,
                editorSensitive = true,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = false,
                clipboardEnabled = false,
                editorSensitive = true,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = true,
                editorSensitive = false,
                noPersonalizedLearning = true,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = true,
                editorSensitive = true,
                noPersonalizedLearning = true,
            ),
        )
    }

    @Test
    fun recentClipboardChipRespectsTtlExpiry() {
        val now = 1_000_000L
        val ttl = KeyboardController.RECENT_CLIPBOARD_CHIP_TTL_MS
        val older = ClipboardEntry(text = "old", timestampMillis = now - ttl - 10_000L)
        val fresh = ClipboardEntry(text = "482910", timestampMillis = now - 30_000L)
        val atBoundary = ClipboardEntry(text = "boundary", timestampMillis = now - ttl)
        val expired = ClipboardEntry(text = "expired", timestampMillis = now - ttl - 1L)
        val future = ClipboardEntry(text = "future", timestampMillis = now + 5_000L)
        val zeroTs = ClipboardEntry(text = "zero", timestampMillis = 0L)

        assertEquals(
            fresh,
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(older, fresh),
                clipboardEnabled = true,
                editorSensitive = false,
                nowMillis = now,
            ),
        )
        assertEquals(
            atBoundary,
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(atBoundary),
                clipboardEnabled = true,
                editorSensitive = false,
                nowMillis = now,
            ),
        )
        assertNull(
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(expired),
                clipboardEnabled = true,
                editorSensitive = false,
                nowMillis = now,
            ),
        )
        assertNull(
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(future),
                clipboardEnabled = true,
                editorSensitive = false,
                nowMillis = now,
            ),
        )
        assertNull(
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(zeroTs),
                clipboardEnabled = true,
                editorSensitive = false,
                nowMillis = now,
            ),
        )
    }

    @Test
    fun recentClipboardChipSuppressedInSensitiveOrNoPersonalizedLearningEditors() {
        val now = 1_000_000L
        val fresh = ClipboardEntry(text = "https://example.com", timestampMillis = now - 5_000L)

        assertNull(
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(fresh),
                clipboardEnabled = true,
                editorSensitive = true,
                noPersonalizedLearning = false,
                nowMillis = now,
            ),
        )
        assertNull(
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(fresh),
                clipboardEnabled = true,
                editorSensitive = false,
                noPersonalizedLearning = true,
                nowMillis = now,
            ),
        )
        assertNull(
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(fresh),
                clipboardEnabled = true,
                editorSensitive = true,
                noPersonalizedLearning = true,
                nowMillis = now,
            ),
        )
    }

    @Test
    fun recentClipboardChipSuppressedWhenClipboardDisabled() {
        val now = 1_000_000L
        val fresh = ClipboardEntry(text = "123456", timestampMillis = now - 2_000L)

        assertNull(
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(fresh),
                clipboardEnabled = false,
                editorSensitive = false,
                nowMillis = now,
            ),
        )
    }

    @Test
    fun recentClipboardChipDismissalHidesCurrentEntryUntilNewCopyArrives() {
        val now = 1_000_000L
        val copied = ClipboardEntry(text = "namaste", timestampMillis = now - 10_000L)
        val recopied = ClipboardEntry(text = "namaste", timestampMillis = now - 1_000L)
        val different = ClipboardEntry(text = "dhanyabad", timestampMillis = now - 2_000L)

        // Dismissed after paste or typing: stays hidden.
        assertNull(
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(copied),
                clipboardEnabled = true,
                editorSensitive = false,
                nowMillis = now,
                dismissedEntry = copied,
            ),
        )
        // Re-copying the same text with a newer timestamp shows the chip again.
        assertEquals(
            recopied,
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(recopied),
                clipboardEnabled = true,
                editorSensitive = false,
                nowMillis = now,
                dismissedEntry = copied,
            ),
        )
        // Copying different text shows the new entry.
        assertEquals(
            different,
            KeyboardController.resolveRecentClipboardChip(
                entries = listOf(different, copied),
                clipboardEnabled = true,
                editorSensitive = false,
                nowMillis = now,
                dismissedEntry = copied,
            ),
        )
    }

    @Test
    fun clipTimestampPreservesSystemValueAndFallsBackWhenZero() {
        assertEquals(
            1_700_000_123_456L,
            ClipboardRepository.resolveClipTimestampMillis(
                clipTimestamp = 1_700_000_123_456L,
                fallbackNowMillis = 1_700_000_999_999L,
            ),
        )
        assertEquals(
            1_700_000_999_999L,
            ClipboardRepository.resolveClipTimestampMillis(
                clipTimestamp = 0L,
                fallbackNowMillis = 1_700_000_999_999L,
            ),
        )
    }

    @Test
    fun clipboardChipPreviewCollapsesNewlinesAndWhitespace() {
        assertEquals(
            "Line one Line two Line three",
            formatClipboardChipPreview("  Line one\n\nLine two\r\n\tLine   three  "),
        )
        assertEquals(
            "https://example.com/path?a=1&b=2",
            formatClipboardChipPreview("https://example.com/path?a=1&b=2"),
        )
    }
}
