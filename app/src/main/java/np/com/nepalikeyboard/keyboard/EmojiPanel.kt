package np.com.nepalikeyboard.keyboard

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.latinStyle
import np.com.nepalikeyboard.util.EmojiCatalog
import np.com.nepalikeyboard.util.EmojiCategory
import np.com.nepalikeyboard.util.EmojiEntry

/**
 * Searchable, categorised emoji picker.
 *
 * The catalog is a compiled-in table (no assets, no fonts of its own - emoji
 * glyphs come from the system font), so filtering is a linear scan over a few
 * hundred entries and never touches disk. Recents come from DataStore and are
 * owned by the controller; this panel only reads them.
 *
 * Search never uses a focusable Compose text input (`BasicTextField`) inside
 * the IME window: tapping the search pill activates inline emoji search mode
 * in [KeyboardHost] so the keyboard's own key grid stays visible and routes
 * keystrokes directly into [ImeUiState.emojiQuery].
 */
@Composable
fun EmojiPanel(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val query = state.emojiQuery
    val searching = query.isNotBlank()
    val entries: List<EmojiEntry> = when {
        searching -> remember(query) { EmojiCatalog.search(query) }
        state.emojiCategory == EmojiCategory.RECENT ->
            remember(state.emojiRecents) {
                state.emojiRecents.map { emoji -> EmojiEntry(emoji = emoji, keywords = emoji) }
            }

        else -> remember(state.emojiCategory) { EmojiCatalog.entriesFor(state.emojiCategory) }
    }

    Column(modifier = modifier.fillMaxSize().background(tokens.panelBackground)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight)
                .padding(horizontal = tokens.sidePadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PanelBackButton(
                label = stringResource(R.string.key_letters),
                tokens = tokens,
                onClick = { sink.onPanelRequested(ImePanel.EMOJI) },
            )
            EmojiSearchBar(
                query = query,
                active = false,
                tokens = tokens,
                barHeight = tokens.toolbarHeight - 8.dp,
                onClick = { sink.onEmojiSearchActiveChanged(true) },
                onClear = { sink.onEmojiQueryChanged("") },
                modifier = Modifier.weight(1f),
            )
            if (state.emojiCategory == EmojiCategory.RECENT && !searching && entries.isNotEmpty()) {
                PanelBackButton(
                    label = stringResource(R.string.emoji_recent_clear),
                    tokens = tokens,
                    onClick = { sink.onClearEmojiRecents() },
                )
            }
            EmojiHeaderIconButton(
                icon = Icons.AutoMirrored.Filled.Backspace,
                description = stringResource(R.string.key_backspace),
                tokens = tokens,
                buttonSize = tokens.toolbarHeight - 8.dp,
                onClick = { sink.onEmojiBackspaceRequested() },
            )
        }

        if (!searching) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = tokens.sidePadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (category in EmojiCategory.entries) {
                    CategoryChip(
                        label = stringResource(categoryLabelRes(category)),
                        selected = category == state.emojiCategory,
                        tokens = tokens,
                        onClick = { sink.onEmojiCategoryChanged(category) },
                    )
                }
            }
        }

        if (entries.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(if (searching) R.string.emoji_empty else R.string.recent_empty),
                    style = latinStyle(14.sp),
                    color = tokens.iconTint,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 44.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(count = entries.size, key = { index -> entries[index].emoji + index }) { index ->
                    val entry = entries[index]
                    EmojiCell(entry = entry, tokens = tokens, onClick = { sink.onEmojiSelected(entry.emoji) })
                }
            }
        }
    }
}

/**
 * Compact inline search header + single-row horizontal emoji results strip
 * rendered directly above [KeyboardSurface] while [ImeUiState.emojiSearchActive]
 * is true.
 */
@Composable
fun EmojiInlineSearchHeader(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val query = state.emojiQuery
    val searching = query.isNotBlank()
    val results: List<EmojiEntry> = when {
        searching -> remember(query) { EmojiCatalog.search(query) }
        state.emojiRecents.isNotEmpty() ->
            remember(state.emojiRecents) {
                state.emojiRecents.map { emoji -> EmojiEntry(emoji = emoji, keywords = emoji) }
            }

        else -> remember { EmojiCatalog.entriesFor(EmojiCategory.SMILEYS) }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.panelBackground)
            .padding(top = 4.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .padding(horizontal = tokens.sidePadding + 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EmojiHeaderIconButton(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                description = stringResource(R.string.emoji_search_back),
                tokens = tokens,
                buttonSize = 36.dp,
                onClick = { sink.onEmojiSearchActiveChanged(false) },
            )
            EmojiSearchBar(
                query = query,
                active = true,
                tokens = tokens,
                barHeight = 36.dp,
                onClick = {},
                onClear = { sink.onEmojiQueryChanged("") },
                modifier = Modifier.weight(1f),
            )
        }

        if (results.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.emoji_empty),
                    style = latinStyle(13.sp),
                    color = tokens.iconTint,
                    maxLines = 1,
                )
            }
        } else {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                contentPadding = PaddingValues(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(count = results.size, key = { index -> results[index].emoji + index }) { index ->
                    val entry = results[index]
                    Box(
                        modifier = Modifier
                            .size(width = 44.dp, height = 40.dp)
                            .clip(RoundedCornerShape(tokens.keyCornerRadius))
                            .clickable(role = Role.Button) { sink.onEmojiSelected(entry.emoji) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = entry.emoji,
                            style = latinStyle(24.sp),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmojiCell(entry: EmojiEntry, tokens: KeyboardTokens, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(RoundedCornerShape(tokens.keyCornerRadius))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = entry.emoji,
            style = latinStyle(24.sp),
            maxLines = 1,
        )
    }
}

/**
 * Non-focusable clickable search pill.
 *
 * Displays either the `Search emoji` placeholder or [query], a subtle blinking
 * caret when [active] is true, and a one-tap clear (`X`) button whenever
 * [query] is non-empty.
 */
@Composable
private fun EmojiSearchBar(
    query: String,
    active: Boolean,
    tokens: KeyboardTokens,
    barHeight: Dp,
    onClick: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(query) {
        scrollState.scrollTo(scrollState.maxValue)
    }

    Row(
        modifier = modifier
            .height(barHeight)
            .clip(CircleShape)
            .background(tokens.panelSurface)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = if (query.isNotEmpty()) 6.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(scrollState),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (query.isEmpty()) {
                if (active) {
                    EmojiSearchCaret(tokens = tokens)
                    Spacer(Modifier.width(2.dp))
                }
                Text(
                    text = stringResource(R.string.emoji_search_hint),
                    style = latinStyle(14.sp),
                    color = tokens.iconTint,
                    maxLines = 1,
                )
            } else {
                Text(
                    text = query,
                    style = latinStyle(14.sp),
                    color = tokens.suggestionText,
                    maxLines = 1,
                )
                if (active) {
                    Spacer(Modifier.width(1.dp))
                    EmojiSearchCaret(tokens = tokens)
                }
            }
        }

        if (query.isNotEmpty()) {
            val clearLabel = stringResource(R.string.emoji_search_clear)
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(tokens.suggestionChip)
                    .clickable(role = Role.Button, onClick = onClear)
                    .semantics { contentDescription = clearLabel },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = null,
                    tint = tokens.iconTint,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
private fun EmojiSearchCaret(tokens: KeyboardTokens) {
    val transition = rememberInfiniteTransition(label = "emojiSearchCaret")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 530),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "emojiSearchCaretAlpha",
    )
    Box(
        modifier = Modifier
            .width(1.5.dp)
            .height(16.dp)
            .clip(CircleShape)
            .background(tokens.iconTintActive.copy(alpha = alpha)),
    )
}

@Composable
private fun EmojiHeaderIconButton(
    icon: ImageVector,
    description: String,
    tokens: KeyboardTokens,
    buttonSize: Dp,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(buttonSize)
            .clip(CircleShape)
            .background(tokens.functionKeyBackground)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tokens.functionKeyLabel,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun CategoryChip(
    label: String,
    selected: Boolean,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(if (selected) tokens.suggestionChipSelected else tokens.functionKeyBackground)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = latinStyle(13.sp, FontWeight.Medium),
            color = if (selected) tokens.suggestionChipSelectedText else tokens.functionKeyLabel,
            maxLines = 1,
        )
    }
}

/**
 * Panel close chip.
 *
 * [label] is shown to the user; the panel it closes is passed as the click
 * action so the toggle in the controller always resolves to "close".
 */
@Composable
private fun PanelBackButton(
    label: String,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(tokens.toolbarHeight - 8.dp)
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(tokens.functionKeyBackground)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = latinStyle(13.sp, FontWeight.Medium),
            color = tokens.functionKeyLabel,
            maxLines = 1,
        )
    }
}

private fun categoryLabelRes(category: EmojiCategory): Int = when (category) {
    EmojiCategory.RECENT -> R.string.emoji_category_recent
    EmojiCategory.SMILEYS -> R.string.emoji_category_smileys
    EmojiCategory.PEOPLE -> R.string.emoji_category_people
    EmojiCategory.ANIMALS -> R.string.emoji_category_animals
    EmojiCategory.FOOD -> R.string.emoji_category_food
    EmojiCategory.TRAVEL -> R.string.emoji_category_travel
    EmojiCategory.ACTIVITIES -> R.string.emoji_category_activities
    EmojiCategory.OBJECTS -> R.string.emoji_category_objects
    EmojiCategory.SYMBOLS -> R.string.emoji_category_symbols
    EmojiCategory.FLAGS -> R.string.emoji_category_flags
}
