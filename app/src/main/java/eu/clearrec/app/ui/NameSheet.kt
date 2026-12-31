package eu.clearrec.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.clearrec.app.R
import eu.clearrec.app.core.isNameTooLong
import eu.clearrec.app.core.sanitizeName
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.ui.theme.LocalClearColors

/** [onDone] gets null if [recording] keeps its name. It is saved in any case. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NameSheet(recording: RecordingRef, onDone: (String?) -> Unit) {
    val colors = LocalClearColors.current
    var name by rememberName(recording.name)
    ModalBottomSheet(
        onDismissRequest = { onDone(null) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.raised,
        contentColor = colors.heading,
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The buttons stay in sight, however little room there is.
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.recording_saved), Modifier.semantics { heading() },
                    color = colors.heading, fontSize = 22.sp,
                )
                Text(stringResource(R.string.recording_saved_text), color = colors.body, fontSize = 16.sp)
                NameField(name, isRecording = true, { name = it }, { onDone(name.text) })
            }
            FlowRow(
                Modifier.align(Alignment.End),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton({ onDone(null) }, Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.skip), fontSize = 16.sp)
                }
                MainButton(stringResource(R.string.save), { onDone(name.text) }, enabled = isName(name.text, isRecording = true))
            }
        }
    }
}

fun isName(text: String, isRecording: Boolean) = sanitizeName(text, isRecording) != null && !isNameTooLong(text, isRecording)

private const val NAME_KEY = "name"

/**
 * Marked as a whole, so that typing replaces it. What is typed survives turning the screen.
 *
 * Saved under a key of its own: rememberSaveable takes the position in the composition as key, and
 * that was another one after turning, because the dialog is then there from the start.
 */
@Composable
private fun rememberName(initial: String): MutableState<TextFieldValue> {
    val registry = LocalSaveableStateRegistry.current
    val name = remember(initial) {
        val saved = registry?.consumeRestored(NAME_KEY) as? List<*>
        val typed = saved?.takeIf { it[0] == initial }?.get(1) as? String
        val selection = if (typed == null) TextRange(0, initial.length) else TextRange(typed.length)
        mutableStateOf(TextFieldValue(typed ?: initial, selection))
    }
    DisposableEffect(registry, initial) {
        val entry = registry?.registerProvider(NAME_KEY) { arrayListOf(initial, name.value.text) }
        onDispose { entry?.unregister() }
    }
    return name
}

@Composable
fun NameField(name: TextFieldValue, isRecording: Boolean, onChange: (TextFieldValue) -> Unit, onDone: () -> Unit) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
    val hint = when {
        name.text.isEmpty() || isName(name.text, isRecording) -> null
        isNameTooLong(name.text, isRecording) -> R.string.name_too_long
        else -> R.string.name_invalid
    }
    OutlinedTextField(
        name, onChange,
        Modifier.fillMaxWidth().focusRequester(focus),
        textStyle = typedNameStyle(),
        label = { Text(stringResource(R.string.name)) },
        supportingText = hint?.let { { Text(stringResource(it)) } },
        isError = hint != null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions { if (isName(name.text, isRecording)) onDone() },
    )
}
