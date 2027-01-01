package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
 * Search activates inline keyboard routing (keeping `KeyboardSurface` visible
 * below a compact result strip) rather than embedding a focusable `BasicTextField`
 * inside `InputMethodService`. Skin-tone selection renders as an in-window
 * overlay inside this panel rather than a Compose `Popup`.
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
                state.emojiRecents.map { emoji -> EmojiCatalog.entryFor(emoji) }
            }

        else -> remember(state.emojiCategory) { EmojiCatalog.entriesFor(state.emojiCategory) }
    }
    var skinToneTarget by remember(state.panel, state.emojiCategory, state.emojiQuery) {
        mutableStateOf<String?>(null)
    }

    Box(modifier = modifier.fillMaxSize().background(tokens.panelBackground)) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(tokens.toolbarHeight)
                    .padding(horizontal = tokens.sidePadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PanelActionChip(
                    label = stringResource(R.string.key_letters),
                    tokens = tokens,
                    onClick = { sink.onPanelRequested(ImePanel.EMOJI) },
                )
                EmojiSearchField(
                    query = query,
                    tokens = tokens,
                    onActivateSearch = { sink.onEmojiSearchActiveChanged(true) },
                    onClear = { sink.onEmojiQueryChanged("") },
                    modifier = Modifier.weight(1f),
                )
                if (state.emojiCategory == EmojiCategory.RECENT && !searching && entries.isNotEmpty()) {
                    PanelActionChip(
                        label = stringResource(R.string.emoji_recent_clear),
                        tokens = tokens,
                        onClick = { sink.onClearEmojiRecents() },
                    )
                }
                EmojiBackspaceButton(
                    tokens = tokens,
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
                    columns = GridCells.Adaptive(minSize = MinAccessibleTouchTarget),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(count = entries.size, key = { index -> entries[index].emoji + index }) { index ->
                        val entry = entries[index]
                        val variants = remember(entry.emoji) { EmojiCatalog.skinToneVariants(entry.emoji) }
                        EmojiCell(
                            entry = entry,
                            tokens = tokens,
                            hasSkinTones = variants.isNotEmpty(),
                            onClick = { sink.onEmojiSelected(entry.emoji) },
                            onLongClick = if (variants.isNotEmpty()) {
                                { skinToneTarget = entry.emoji }
                            } else {
                                null
                            },
                        )
                    }
                }
            }
        }

        val activeTarget = skinToneTarget
        if (activeTarget != null) {
            val variants = remember(activeTarget) { EmojiCatalog.skinToneVariants(activeTarget) }
            if (variants.isNotEmpty()) {
                SkinTonePickerOverlay(
                    variants = variants,
                    tokens = tokens,
                    onSelect = { chosen ->
                        skinToneTarget = null
                        sink.onEmojiSelected(chosen)
                    },
                    onDismiss = { skinToneTarget = null },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/**
 * Compact inline emoji search bar and horizontal result strip shown above
 * `KeyboardSurface` while `state.emojiSearchActive` is true.
 */
@Composable
internal fun EmojiSearchStrip(
    state: ImeUiState,
    sink: KeyboardActionSink,
    onOpenSkinTones: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val query = state.emojiQuery
    val searching = query.isNotBlank()
    val results: List<EmojiEntry> = when {
        searching -> remember(query) { EmojiCatalog.search(query) }
        state.emojiRecents.isNotEmpty() -> remember(state.emojiRecents) {
            state.emojiRecents.map { emoji -> EmojiCatalog.entryFor(emoji) }
        }

        else -> remember { EmojiCatalog.SMILEYS.take(24) }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.panelBackground),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight)
                .padding(horizontal = tokens.sidePadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AccessiblePanelIconButton(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.emoji_search_back),
                tint = tokens.functionKeyLabel,
                onClick = { sink.onEmojiSearchActiveChanged(false) },
                containerColor = tokens.functionKeyBackground,
                shape = RoundedCornerShape(tokens.functionCornerRadius),
                visualWidth = tokens.toolbarHeight - 6.dp,
                visualHeight = tokens.toolbarHeight - 6.dp,
                iconSize = 18.dp,
            )

            EmojiSearchField(
                query = query,
                tokens = tokens,
                active = true,
                onActivateSearch = { /* already active */ },
                onClear = { sink.onEmojiQueryChanged("") },
                modifier = Modifier.weight(1f),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(MinAccessibleTouchTarget),
            contentAlignment = Alignment.Center,
        ) {
            if (searching && results.isEmpty()) {
                Text(
                    text = stringResource(R.string.emoji_empty),
                    style = latinStyle(13.sp),
                    color = tokens.iconTint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            } else {
                LazyRow(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = tokens.sidePadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(count = results.size, key = { index -> results[index].emoji + index }) { index ->
                        val entry = results[index]
                        val variants = remember(entry.emoji) { EmojiCatalog.skinToneVariants(entry.emoji) }
                        EmojiStripCell(
                            entry = entry,
                            tokens = tokens,
                            hasSkinTones = variants.isNotEmpty(),
                            onClick = { sink.onEmojiSelected(entry.emoji) },
                            onLongClick = if (variants.isNotEmpty()) {
                                { onOpenSkinTones(entry.emoji) }
                            } else {
                                null
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmojiCell(
    entry: EmojiEntry,
    tokens: KeyboardTokens,
    hasSkinTones: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
) {
    val emojiLabel = remember(entry.emoji, entry.keywords) { EmojiCatalog.labelFor(entry) }
    val skinToneHint = if (hasSkinTones) stringResource(R.string.emoji_skin_tone_picker) else null
    AccessiblePanelKeyCell(
        contentDescription = emojiLabel,
        onClick = onClick,
        onLongClick = onLongClick,
        onLongClickLabel = skinToneHint,
        shape = RoundedCornerShape(tokens.keyCornerRadius),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = entry.emoji,
            style = latinStyle(24.sp),
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {},
        )
        if (hasSkinTones) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 4.dp, bottom = 4.dp)
                    .size(4.dp)
                    .clip(CircleShape)
                    .background(tokens.iconTint.copy(alpha = 0.55f)),
            )
        }
    }
}

@Composable
private fun EmojiStripCell(
    entry: EmojiEntry,
    tokens: KeyboardTokens,
    hasSkinTones: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
) {
    val emojiLabel = remember(entry.emoji, entry.keywords) { EmojiCatalog.labelFor(entry) }
    val skinToneHint = if (hasSkinTones) stringResource(R.string.emoji_skin_tone_picker) else null
    AccessiblePanelKeyCell(
        contentDescription = emojiLabel,
        onClick = onClick,
        onLongClick = onLongClick,
        onLongClickLabel = skinToneHint,
        shape = RoundedCornerShape(tokens.keyCornerRadius),
    ) {
        Text(
            text = entry.emoji,
            style = latinStyle(23.sp),
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {},
        )
        if (hasSkinTones) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 3.dp, bottom = 3.dp)
                    .size(4.dp)
                    .clip(CircleShape)
                    .background(tokens.iconTint.copy(alpha = 0.55f)),
            )
        }
    }
}

@Composable
private fun EmojiSearchField(
    query: String,
    tokens: KeyboardTokens,
    onActivateSearch: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    val searchHint = stringResource(R.string.emoji_search_hint)
    val clearLabel = stringResource(R.string.emoji_search_clear)
    val pillShape = RoundedCornerShape(tokens.functionCornerRadius)

    Box(
        modifier = modifier
            .heightIn(min = MinAccessibleTouchTarget)
            .then(
                if (active) {
                    Modifier
                } else {
                    Modifier.clickable(role = Role.Button, onClick = onActivateSearch)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight - 6.dp)
                .clip(pillShape)
                .background(tokens.panelSurface)
                .then(
                    if (active) {
                        Modifier.border(
                            width = 1.dp,
                            color = tokens.suggestionChipSelected.copy(alpha = 0.7f),
                            shape = pillShape,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(
                    start = 8.dp,
                    end = if (query.isNotEmpty()) MinAccessibleTouchTarget else 8.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = tokens.iconTint,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (query.isNotEmpty()) query else searchHint,
                    style = latinStyle(13.sp),
                    color = if (query.isNotEmpty()) tokens.suggestionText else tokens.iconTint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (active && query.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .padding(start = 1.dp)
                            .width(1.5.dp)
                            .height(15.dp)
                            .background(tokens.suggestionChipSelected),
                    )
                }
            }
        }
        if (query.isNotEmpty()) {
            AccessiblePanelIconButton(
                icon = Icons.Filled.Close,
                contentDescription = clearLabel,
                tint = tokens.iconTint,
                onClick = onClear,
                shape = CircleShape,
                visualWidth = 26.dp,
                visualHeight = 26.dp,
                iconSize = 16.dp,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }
}

@Composable
private fun EmojiBackspaceButton(
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    AccessiblePanelIconButton(
        icon = Icons.AutoMirrored.Filled.Backspace,
        contentDescription = stringResource(R.string.key_backspace),
        tint = tokens.functionKeyLabel,
        onClick = onClick,
        containerColor = tokens.functionKeyBackground,
        shape = RoundedCornerShape(tokens.functionCornerRadius),
        visualWidth = 42.dp,
        visualHeight = tokens.toolbarHeight - 4.dp,
        iconSize = 19.dp,
    )
}

/**
 * In-window skin-tone picker overlay.
 *
 * Rendered inside the IME's own Compose hierarchy rather than a Compose `Popup`,
 * because creating a focusable popup window from `InputMethodService` throws
 * `BadTokenException` or steals focus and dismisses the keyboard.
 */
@Composable
internal fun SkinTonePickerOverlay(
    variants: List<String>,
    tokens: KeyboardTokens,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrimInteraction = remember { MutableInteractionSource() }
    val pickerDescription = stringResource(R.string.emoji_skin_tone_picker)
    val baseLabel = remember(variants) {
        variants.firstOrNull()?.let { EmojiCatalog.labelFor(EmojiCatalog.entryFor(it)) }.orEmpty()
    }

    Box(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.24f))
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = onDismiss,
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .shadow(6.dp, SkinToneCardShape)
                .clip(SkinToneCardShape)
                .background(tokens.panelSurface)
                .border(1.dp, tokens.divider, SkinToneCardShape)
                .padding(horizontal = 4.dp, vertical = 4.dp)
                .semantics { contentDescription = pickerDescription },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            for ((index, variant) in variants.withIndex()) {
                val toneLabel = stringResource(skinToneLabelRes(index))
                val variantDescription = if (baseLabel.isNotEmpty()) {
                    stringResource(R.string.emoji_skin_tone_variant_desc, baseLabel, toneLabel)
                } else {
                    toneLabel
                }
                AccessiblePanelKeyCell(
                    contentDescription = variantDescription,
                    onClick = { onSelect(variant) },
                    shape = RoundedCornerShape(tokens.keyCornerRadius),
                ) {
                    Text(
                        text = variant,
                        style = latinStyle(26.sp),
                        maxLines = 1,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
        }
    }
}

private fun skinToneLabelRes(index: Int): Int = when (index) {
    0 -> R.string.emoji_skin_tone_default
    1 -> R.string.emoji_skin_tone_light
    2 -> R.string.emoji_skin_tone_medium_light
    3 -> R.string.emoji_skin_tone_medium
    4 -> R.string.emoji_skin_tone_medium_dark
    5 -> R.string.emoji_skin_tone_dark
    else -> R.string.emoji_skin_tone_default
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

private val SkinToneCardShape = RoundedCornerShape(14.dp)
