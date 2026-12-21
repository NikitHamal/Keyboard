package np.com.nepalikeyboard.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ui.theme.devanagariStyle

private enum class GuideTab(@StringRes val labelRes: Int) {
    VOWELS(R.string.guide_tab_vowels),
    CONSONANTS(R.string.guide_tab_consonants),
    SPECIALS(R.string.guide_tab_specials),
}

@Immutable
private data class PhoneticEntry(
    val devanagari: String,
    val roman: String,
    val matra: String = "",
)

@Immutable
private data class SpecialEntry(
    val devanagari: String,
    val roman: String? = null,
    @StringRes val romanRes: Int? = null,
    @StringRes val labelRes: Int,
    @StringRes val exampleRes: Int,
)

private val VOWEL_ENTRIES = listOf(
    PhoneticEntry("अ", "a"),
    PhoneticEntry("आ", "aa", "ा"),
    PhoneticEntry("इ", "i", "ि"),
    PhoneticEntry("ई", "ee", "ी"),
    PhoneticEntry("उ", "u", "ु"),
    PhoneticEntry("ऊ", "oo", "ू"),
    PhoneticEntry("ऋ", "ri", "ृ"),
    PhoneticEntry("ए", "e", "े"),
    PhoneticEntry("ऐ", "ai", "ै"),
    PhoneticEntry("ओ", "o", "ो"),
    PhoneticEntry("औ", "au", "ौ"),
    PhoneticEntry("अं", "aM", "ं"),
)

private val CONSONANT_ENTRIES = listOf(
    PhoneticEntry("क", "ka"), PhoneticEntry("ख", "kha"), PhoneticEntry("ग", "ga"), PhoneticEntry("घ", "gha"), PhoneticEntry("ङ", "nga"),
    PhoneticEntry("च", "cha"), PhoneticEntry("छ", "chha"), PhoneticEntry("ज", "ja"), PhoneticEntry("झ", "jha"), PhoneticEntry("ञ", "yna"),
    PhoneticEntry("ट", "Ta"), PhoneticEntry("ठ", "Tha"), PhoneticEntry("ड", "Da"), PhoneticEntry("ढ", "Dha"), PhoneticEntry("ण", "Na"),
    PhoneticEntry("त", "ta"), PhoneticEntry("थ", "tha"), PhoneticEntry("द", "da"), PhoneticEntry("ध", "dha"), PhoneticEntry("न", "na"),
    PhoneticEntry("प", "pa"), PhoneticEntry("फ", "pha"), PhoneticEntry("ब", "ba"), PhoneticEntry("भ", "bha"), PhoneticEntry("म", "ma"),
    PhoneticEntry("य", "ya"), PhoneticEntry("र", "ra"), PhoneticEntry("ल", "la"), PhoneticEntry("व", "wa / va"),
    PhoneticEntry("श", "sha"), PhoneticEntry("ष", "shha"), PhoneticEntry("स", "sa"), PhoneticEntry("ह", "ha"),
)

private val SPECIAL_ENTRIES = listOf(
    SpecialEntry("क्ष", roman = "ksha", labelRes = R.string.guide_ksha_label, exampleRes = R.string.guide_ksha_example),
    SpecialEntry("त्र", roman = "tra", labelRes = R.string.guide_tra_label, exampleRes = R.string.guide_tra_example),
    SpecialEntry("ज्ञ", roman = "gya", labelRes = R.string.guide_gya_label, exampleRes = R.string.guide_gya_example),
    SpecialEntry("श्र", roman = "shra", labelRes = R.string.guide_shra_label, exampleRes = R.string.guide_shra_example),
    SpecialEntry("ऋ", roman = "ri", labelRes = R.string.guide_ri_label, exampleRes = R.string.guide_ri_example),
    SpecialEntry("्", romanRes = R.string.guide_halanta_roman, labelRes = R.string.guide_halanta_label, exampleRes = R.string.guide_halanta_example),
    SpecialEntry("ँ", romanRes = R.string.guide_chandrabindu_roman, labelRes = R.string.guide_chandrabindu_label, exampleRes = R.string.guide_chandrabindu_example),
    SpecialEntry("ं", romanRes = R.string.guide_anusvara_roman, labelRes = R.string.guide_anusvara_label, exampleRes = R.string.guide_anusvara_example),
    SpecialEntry("।", romanRes = R.string.guide_danda_roman, labelRes = R.string.guide_danda_label, exampleRes = R.string.guide_danda_example),
)

@Composable
internal fun PhoneticGuideScreen(modifier: Modifier = Modifier) {
    SettingsList(modifier) {
        Text(
            stringResource(R.string.guide_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
        )
        PhoneticGuideContent()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneticGuideContent(modifier: Modifier = Modifier) {
    var selectedTab by rememberSaveable { mutableStateOf(GuideTab.VOWELS) }
    Column(modifier.fillMaxWidth()) {
        PrimaryTabRow(selectedTabIndex = selectedTab.ordinal) {
            GuideTab.entries.forEach { tab ->
                Tab(
                    selected = selectedTab == tab,
                    onClick = { selectedTab = tab },
                    text = { Text(stringResource(tab.labelRes), maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        when (selectedTab) {
            GuideTab.VOWELS -> PhoneticGrid(VOWEL_ENTRIES, columns = 4)
            GuideTab.CONSONANTS -> PhoneticGrid(CONSONANT_ENTRIES, columns = 4)
            GuideTab.SPECIALS -> SpecialsList(SPECIAL_ENTRIES)
        }
    }
}

@Composable
private fun PhoneticGrid(entries: List<PhoneticEntry>, columns: Int) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.chunked(columns).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                row.forEach { item ->
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.surfaceContainerLow)
                            .padding(vertical = 10.dp, horizontal = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                item.devanagari,
                                style = devanagariStyle(22.sp, FontWeight.Medium),
                                color = colors.onSurface,
                            )
                            if (item.matra.isNotEmpty()) {
                                Spacer(Modifier.width(3.dp))
                                Text(
                                    item.matra,
                                    style = devanagariStyle(14.sp),
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            item.roman,
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = colors.primary,
                            maxLines = 1,
                        )
                    }
                }
                repeat(columns - row.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SpecialsList(entries: List<SpecialEntry>) {
    val colors = MaterialTheme.colorScheme
    ConnectedGroup {
        entries.forEach { item ->
            val romanKey = item.roman ?: stringResource(requireNotNull(item.romanRes))
            SettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .width(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.secondaryContainer)
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            item.devanagari,
                            style = devanagariStyle(22.sp, FontWeight.Medium),
                            color = colors.onSecondaryContainer,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(item.labelRes),
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.onSurface,
                        )
                        Text(
                            stringResource(item.exampleRes),
                            style = devanagariStyle(13.sp),
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Text(
                        romanKey,
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        color = colors.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.surfaceContainerHigh)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}
