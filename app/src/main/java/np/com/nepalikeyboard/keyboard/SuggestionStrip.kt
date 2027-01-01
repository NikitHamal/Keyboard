package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.data.ClipboardEntry
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.devanagariStyle
import np.com.nepalikeyboard.ui.theme.latinStyle

/**
 * Suggestion strip, Gboard style with Material 3 Expressive accents.
 *
 * Ordering is decided by the engine and never re-sorted here: the letters exactly as typed lead (Gboard
 * order), the TinyLM pick follows as a filled stadium chip and alternatives trail as quiet text separated by
 * hairlines. A chain icon marks a chip that will be glued to the previous word
 * (padayog). Tapping a chip commits exactly its `text`.
 */
@Composable
fun SuggestionStrip(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    if (state.isSecure) {
        StripNotice(text = stringResource(R.string.secure_field_notice), tokens = tokens, modifier = modifier)
        return
    }
    val undo = state.undo
    val candidates = state.candidates
    val recentClipboard = state.recentClipboardChip
    val scrollState = rememberScrollState()
    var pendingRemoveCandidate by remember { mutableStateOf<Candidate?>(null) }
    LaunchedEffect(candidates, state.romanBuffer, undo) {
        pendingRemoveCandidate = null
    }
    LaunchedEffect(state.romanBuffer.isEmpty(), candidates.firstOrNull()?.text, undo, recentClipboard) {
        if (scrollState.value != 0) scrollState.scrollTo(0)
    }
    val pendingRemove = pendingRemoveCandidate
    if (pendingRemove != null) {
        RemoveConfirmationRow(
            candidate = pendingRemove,
            tokens = tokens,
            onConfirm = {
                pendingRemoveCandidate = null
                sink.onCandidateRemoved(pendingRemove)
            },
            onCancel = { pendingRemoveCandidate = null },
            modifier = modifier,
        )
        return
    }
    if (candidates.isEmpty()) {
        val roman = state.romanBuffer
        val preview = state.composingPreview
        if (undo != null || roman.isNotEmpty() || preview.isNotEmpty()) {
            Row(
                modifier = modifier.horizontalScroll(scrollState).padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (undo != null) {
                    UndoChip(
                        tokens = tokens,
                        onClick = { sink.onUndoRequested() },
                    )
                }
                if (roman.isNotEmpty()) {
                    CandidateChip(
                        candidate = Candidate(text = roman, kind = CandidateKind.LITERAL, score = Int.MAX_VALUE),
                        primary = preview.isEmpty(),
                        tokens = tokens,
                        onClick = {
                            sink.onCandidateSelected(
                                Candidate(text = roman, kind = CandidateKind.LITERAL, score = Int.MAX_VALUE),
                            )
                        },
                    )
                }
                if (preview.isNotEmpty() && preview != roman) {
                    val previewCandidate = Candidate(
                        text = preview,
                        hint = roman,
                        kind = CandidateKind.TRANSLITERATION,
                        score = Int.MAX_VALUE - 1,
                    )
                    CandidateChip(
                        candidate = previewCandidate,
                        primary = true,
                        tokens = tokens,
                        onClick = { sink.onCandidateSelected(previewCandidate) },
                        onLongClick = { pendingRemoveCandidate = previewCandidate },
                    )
                }
            }
        } else if (recentClipboard != null) {
            Row(
                modifier = modifier.padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ClipboardPasteChip(
                    entry = recentClipboard,
                    tokens = tokens,
                    onClick = { sink.onClipboardEntrySelected(recentClipboard) },
                )
            }
        } else {
            Box(modifier)
        }
        return
    }
    val primaryIndex = primaryCandidateIndex(candidates)
    Row(
        modifier = modifier
            .horizontalScroll(scrollState)
            .padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (undo != null) {
            UndoChip(
                tokens = tokens,
                onClick = { sink.onUndoRequested() },
            )
            Box(Modifier.width(4.dp))
        }
        for (index in candidates.indices) {
            val candidate = candidates[index]
            val prevIsUtility = index > 0 && candidates[index - 1].kind == CandidateKind.UTILITY
            val isUtility = candidate.kind == CandidateKind.UTILITY
            val isEmoji = candidate.kind == CandidateKind.EMOJI
            if (index > 0 &&
                index != primaryIndex &&
                index - 1 != primaryIndex &&
                !isUtility &&
                !prevIsUtility &&
                !isEmoji
            ) {
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .size(width = 1.dp, height = 18.dp)
                        .background(tokens.divider),
                )
            }
            val isPrimary = index == primaryIndex && (
                candidate.kind != CandidateKind.LITERAL ||
                    (state.romanBuffer.isNotEmpty() && candidate.text == state.romanBuffer)
                )
            CandidateChip(
                candidate = candidate,
                primary = isPrimary,
                tokens = tokens,
                onClick = { sink.onCandidateSelected(candidate) },
                onLongClick = if (isRemovableCandidate(candidate)) {
                    { pendingRemoveCandidate = candidate }
                } else {
                    null
                },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CandidateChip(
    candidate: Candidate,
    primary: Boolean,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val literal = candidate.kind == CandidateKind.LITERAL
    val utility = candidate.kind == CandidateKind.UTILITY
    val emoji = candidate.kind == CandidateKind.EMOJI
    val labelColor = when {
        primary -> tokens.suggestionChipSelectedText
        utility -> tokens.accentKeyLabel
        emoji -> tokens.functionKeyLabel
        literal -> tokens.iconTint
        else -> tokens.suggestionText
    }
    val chipBackground = when {
        primary -> tokens.suggestionChipSelected
        utility -> tokens.accentKeyBackground
        emoji -> tokens.functionKeyBackground
        else -> androidx.compose.ui.graphics.Color.Transparent
    }
    val labelStyle = when {
        emoji -> latinStyle(18.sp, FontWeight.Normal)
        candidate.usesDevanagari -> devanagariStyle(
            if (primary) 18.sp else 17.sp,
            if (primary || utility) FontWeight.Medium else FontWeight.Normal,
        )
        else -> latinStyle(15.sp, if (primary || utility) FontWeight.Medium else FontWeight.Normal)
    }
    val emojiDescription = if (emoji) {
        val label = candidate.hint?.takeIf { it.isNotBlank() && it != candidate.display }
            ?.let { "${candidate.display}, $it" }
            ?: candidate.display
        stringResource(R.string.emoji_suggestion_chip_desc, label)
    } else {
        null
    }
    val semanticsModifier = if (emojiDescription != null) {
        Modifier.semantics { contentDescription = emojiDescription }
    } else {
        Modifier
    }
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .widthIn(min = 48.dp)
            .clip(PillShape)
            .then(semanticsModifier)
            .combinedClickable(
                role = if (emoji) Role.Button else null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(horizontal = if (emoji) 3.dp else 0.dp, vertical = 4.dp)
            .clip(PillShape)
            .background(chipBackground)
            .padding(horizontal = if (primary) 14.dp else if (utility || emoji) 12.dp else 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (candidate.joinPrev) {
                Icon(
                    imageVector = Icons.Filled.Link,
                    contentDescription = null,
                    tint = labelColor,
                    modifier = Modifier.size(13.dp),
                )
                Box(Modifier.width(3.dp))
            }
            Text(
                text = candidate.display,
                style = labelStyle,
                color = labelColor,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun UndoChip(
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    val label = stringResource(R.string.undo_action)
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .widthIn(min = 48.dp)
            .clip(PillShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp)
            .clip(PillShape)
            .background(tokens.suggestionChipSelected)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Undo,
                contentDescription = null,
                tint = tokens.suggestionChipSelectedText,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = latinStyle(14.sp, FontWeight.Medium),
                color = tokens.suggestionChipSelectedText,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ClipboardPasteChip(
    entry: ClipboardEntry,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    val preview = formatClipboardChipPreview(entry.text)
    if (preview.isEmpty()) return
    val description = stringResource(R.string.clipboard_paste_chip_desc, preview)
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .widthIn(min = 48.dp)
            .clip(PillShape)
            .semantics { contentDescription = description }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp)
            .clip(PillShape)
            .background(tokens.accentKeyBackground)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.ContentPaste,
                contentDescription = null,
                tint = tokens.accentKeyLabel,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = preview,
                style = latinStyle(14.sp, FontWeight.Medium),
                color = tokens.accentKeyLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RemoveConfirmationRow(
    candidate: Candidate,
    tokens: KeyboardTokens,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val confirmLabel = stringResource(R.string.suggestion_remove_confirm, candidate.display)
    val cancelLabel = stringResource(R.string.suggestion_remove_cancel)
    val containerColor = MaterialTheme.colorScheme.errorContainer
    val contentColor = MaterialTheme.colorScheme.onErrorContainer
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxHeight()
                .widthIn(min = 48.dp)
                .clip(PillShape)
                .semantics { contentDescription = confirmLabel }
                .clickable(role = Role.Button, onClick = onConfirm)
                .padding(vertical = 4.dp)
                .clip(PillShape)
                .background(containerColor)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = confirmLabel,
                    style = if (candidate.usesDevanagari) {
                        devanagariStyle(14.sp, FontWeight.Medium)
                    } else {
                        latinStyle(14.sp, FontWeight.Medium)
                    },
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(min = 44.dp)
                .clip(PillShape)
                .semantics { contentDescription = cancelLabel }
                .clickable(role = Role.Button, onClick = onCancel)
                .padding(vertical = 4.dp)
                .clip(PillShape)
                .background(tokens.functionKeyBackground)
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = null,
                tint = tokens.functionKeyLabel,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

internal fun isRemovableCandidate(candidate: Candidate): Boolean = when (candidate.kind) {
    CandidateKind.PERSONAL,
    CandidateKind.PREDICTION,
    CandidateKind.LEXICAL,
    CandidateKind.TRANSLITERATION,
    -> true
    CandidateKind.LITERAL,
    CandidateKind.UTILITY,
    CandidateKind.EMOJI,
    CandidateKind.HANDWRITING,
    -> false
}

internal fun primaryCandidateIndex(candidates: List<Candidate>): Int = when {
    candidates.size > 1 &&
        candidates[0].kind == CandidateKind.LITERAL &&
        (candidates[1].kind == CandidateKind.TRANSLITERATION || candidates[1].autoCorrect) -> 1
    candidates.isNotEmpty() &&
        candidates[0].kind != CandidateKind.UTILITY &&
        candidates[0].kind != CandidateKind.EMOJI -> 0
    else -> -1
}

internal fun formatClipboardChipPreview(text: String): String =
    text.replace(WHITESPACE_RUN_REGEX, " ").trim()

@Composable
private fun StripNotice(text: String, tokens: KeyboardTokens, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = tokens.sidePadding + 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = latinStyle(13.sp),
            color = tokens.iconTint,
            maxLines = 1,
        )
    }
}

private val PillShape = RoundedCornerShape(50)
private val WHITESPACE_RUN_REGEX = Regex("\\s+")
