package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ime.WriteStatus
import np.com.nepalikeyboard.ime.WriteTool
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.devanagariStyle
import np.com.nepalikeyboard.ui.theme.latinStyle

/**
 * Writing tools: Fix (spelling, spacing, joined postpositions), Formal (तपाईं/उहाँ register) and Summary.
 *
 * A tool reads the selected text, or the whole field when nothing is selected, and shows its proposal here;
 * nothing in the field changes until the user taps Replace. Everything runs on the phone.
 */
@Composable
fun WritePanel(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val write = state.write

    Column(modifier = modifier.fillMaxSize().background(tokens.panelBackground)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight + 8.dp)
                .padding(horizontal = tokens.sidePadding + 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ToolChip(stringResource(R.string.write_fix), stringResource(R.string.write_fix_ne), write.tool == WriteTool.FIX, tokens) { sink.onWriteToolRequested(WriteTool.FIX) }
                ToolChip(stringResource(R.string.write_formal), stringResource(R.string.write_formal_ne), write.tool == WriteTool.FORMAL, tokens) { sink.onWriteToolRequested(WriteTool.FORMAL) }
                ToolChip(stringResource(R.string.write_summary), stringResource(R.string.write_summary_ne), write.tool == WriteTool.SUMMARY, tokens) { sink.onWriteToolRequested(WriteTool.SUMMARY) }
            }
            ActionChip(stringResource(R.string.key_letters), primary = false, tokens = tokens) { sink.onPanelRequested(ImePanel.WRITE) }
        }

        val message = when (write.status) {
            WriteStatus.IDLE -> stringResource(R.string.write_hint)
            WriteStatus.WORKING -> stringResource(R.string.write_working)
            WriteStatus.NO_TEXT -> stringResource(R.string.write_no_text)
            WriteStatus.UNCHANGED -> stringResource(R.string.write_unchanged)
            WriteStatus.READY -> null
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(tokens.panelSurface)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            if (message != null) {
                Text(
                    text = message,
                    style = latinStyle(14.sp),
                    color = tokens.iconTint,
                    modifier = Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()),
                )
            } else {
                Text(
                    text = write.result,
                    style = devanagariStyle(16.sp),
                    color = tokens.functionKeyLabel,
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight + 8.dp)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(if (write.selection) R.string.write_scope_selection else R.string.write_scope_field),
                style = latinStyle(13.sp),
                color = tokens.iconTint,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            if (write.status == WriteStatus.READY) {
                ActionChip(stringResource(R.string.write_replace), primary = true, tokens = tokens) { sink.onWriteApply() }
            }
        }
    }
}

@Composable
private fun ToolChip(label: String, nepali: String, selected: Boolean, tokens: KeyboardTokens, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) tokens.suggestionChipSelected else tokens.functionKeyBackground)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button; contentDescription = label }
            .padding(horizontal = 12.dp, vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val color = if (selected) tokens.suggestionChipSelectedText else tokens.functionKeyLabel
        Text(text = label, style = latinStyle(12.sp, FontWeight.SemiBold), color = color, maxLines = 1)
        Text(text = nepali, style = devanagariStyle(12.sp, lineHeightMultiplier = 1.3f), color = color, maxLines = 1)
    }
}

@Composable
private fun ActionChip(label: String, primary: Boolean, tokens: KeyboardTokens, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(tokens.toolbarHeight - 6.dp)
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(if (primary) tokens.suggestionChipSelected else tokens.functionKeyBackground)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = latinStyle(12.sp, FontWeight.SemiBold),
            color = if (primary) tokens.suggestionChipSelectedText else tokens.functionKeyLabel,
            maxLines = 1,
        )
    }
}
