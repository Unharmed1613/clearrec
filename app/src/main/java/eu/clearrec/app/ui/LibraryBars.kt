package eu.clearrec.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.R
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.ui.theme.LocalClearColors

/**
 * In place of the path to [folder]. [query] and [isTyping] are only what the field begins with;
 * [onSearch] gets null at the end.
 */
@Composable
fun SearchBar(
    folder: FolderPath, query: String, onSearch: (String?) -> Unit,
    isTyping: Boolean, onTyping: (Boolean) -> Unit, modifier: Modifier,
) {
    var typed by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // The field reports that it is not focused before the effect runs.
    val beginsTyping = remember { isTyping }
    LaunchedEffect(Unit) {
        // Back from something found, the keyboard would cover the others.
        if (beginsTyping) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    val label = stringResource(R.string.search_in, folderLabel(folder))
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            typed,
            {
                val isNew = it.text != typed.text
                typed = it
                if (isNew) onSearch(it.text)
            },
            Modifier
                .weight(1f)
                .padding(vertical = 4.dp)
                .focusRequester(focus)
                .onFocusChanged { onTyping(it.isFocused) }
                // The placeholder is gone once something is typed.
                .semantics { contentDescription = label },
            placeholder = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions { keyboard?.hide() },
        )
        IconAction(R.drawable.ic_close, stringResource(R.string.end_search), { onSearch(null) })
    }
}

/** In place of the path or the search while recordings are being picked. */
@Composable
fun PickBar(count: Int, onAll: () -> Unit, onEnd: () -> Unit, modifier: Modifier) =
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        IconAction(R.drawable.ic_close, stringResource(R.string.end_picking), onEnd)
        // One line even with a large font. If at all, the end is missing and not the number.
        BasicText(
            stringResource(R.string.picked, count),
            Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
            style = TextStyle(color = LocalClearColors.current.heading), maxLines = 1, overflow = TextOverflow.Ellipsis,
            autoSize = TextAutoSize.StepBased(10.sp, 20.sp, 0.5.sp),
        )
        IconAction(R.drawable.ic_select_all, stringResource(R.string.pick_all), onAll)
    }

/** In place of the record button: what can be done with [entries], the picked recordings. */
@Composable
fun PickActions(viewModel: AppViewModel, entries: List<RecordingEntry>, isColumn: Boolean) {
    val refs = entries.map { it.ref }
    val enabled by viewModel.mayChange.collectAsStateWithLifecycle()
    val move = @Composable { modifier: Modifier ->
        PickAction(R.drawable.ic_folder, R.string.move, enabled, { viewModel.chooseFolderFor(refs) }, modifier)
    }
    val share = @Composable { modifier: Modifier ->
        PickAction(R.drawable.ic_share, R.string.share, enabled, { viewModel.openShare(entries) }, modifier)
    }
    val delete = @Composable { modifier: Modifier ->
        PickAction(R.drawable.ic_delete, R.string.delete, enabled, { viewModel.moveToTrash(refs) }, modifier)
    }
    if (isColumn) {
        // As wide as the widest of them.
        Column(Modifier.width(IntrinsicSize.Max), Arrangement.spacedBy(12.dp)) {
            move(Modifier.fillMaxWidth())
            share(Modifier.fillMaxWidth())
            delete(Modifier.fillMaxWidth())
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            move(Modifier.weight(1f))
            share(Modifier.weight(1f))
            delete(Modifier.weight(1f))
        }
    }
}

@Composable
private fun PickAction(@DrawableRes icon: Int, text: Int, enabled: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val colors = LocalClearColors.current
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(colors.quiet)
            .clickable(enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .sizeIn(minWidth = 72.dp, minHeight = 72.dp)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        Arrangement.Center,
        Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(icon), null, tint = colors.heading)
        // Three of them side by side leave little room for a large font.
        BasicText(
            stringResource(text), style = TextStyle(color = colors.heading), maxLines = 1,
            overflow = TextOverflow.Ellipsis, autoSize = TextAutoSize.StepBased(6.sp, 16.sp, 0.5.sp),
        )
    }
}
