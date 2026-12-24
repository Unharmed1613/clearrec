package eu.clearrec.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.clearrec.app.R
import eu.clearrec.app.storage.FolderPath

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
