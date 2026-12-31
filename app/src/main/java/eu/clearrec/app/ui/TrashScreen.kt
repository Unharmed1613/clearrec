package eu.clearrec.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.Dialog
import eu.clearrec.app.R
import eu.clearrec.app.core.daysLeft
import eu.clearrec.app.storage.TrashEntry
import eu.clearrec.app.ui.theme.LocalClearColors
import java.time.Instant

@Composable
fun TrashScreen(viewModel: AppViewModel, ways: WaysOut) {
    val content by viewModel.trash.collectAsStateWithLifecycle()
    val mayChange by viewModel.mayChange.collectAsStateWithLifecycle()
    val colors = LocalClearColors.current
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.trash), viewModel::back)
        val rest = Modifier.weight(1f).fillMaxWidth()
        val error = content.error
        when {
            !content.loaded -> Box(rest)
            error != null -> ListError(viewModel, error, ways, rest)
            content.entries.isEmpty() ->
                Hint(stringResource(R.string.trash_empty), stringResource(R.string.trash_hint), rest)
            else -> LazyColumn(
                rest,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Text(stringResource(R.string.trash_hint), color = colors.body, fontSize = 15.sp)
                    TextButton(
                        { viewModel.open(Dialog.EmptyTrash(content.entries.map { it.entry.ref })) },
                        Modifier.heightIn(min = 48.dp), enabled = mayChange, contentPadding = PaddingValues(0.dp),
                    ) { Text(stringResource(R.string.empty_trash), fontSize = 16.sp) }
                }
                // With keys, so that a tap begun on one recording does not end on the next.
                items(content.entries, { it.entry.ref.uri.toString() }) { TrashRow(viewModel, it, mayChange) }
            }
        }
    }
}

@Composable
private fun TrashRow(viewModel: AppViewModel, item: TrashEntry, enabled: Boolean) {
    val colors = LocalClearColors.current
    val ref = item.entry.ref
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.card)
            .heightIn(min = 64.dp)
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(shownName(ref.name), color = colors.heading, fontSize = 17.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            val days = daysLeft(item.trashedAt, Instant.now())
            Text(
                if (days > 0) pluralStringResource(R.plurals.days_left, days, days) else stringResource(R.string.days_left_none),
                color = colors.body, fontSize = 14.sp,
            )
        }
        IconAction(
            R.drawable.ic_restore, stringResource(R.string.restore_named, ref.name), { viewModel.restore(listOf(ref)) }, enabled,
        )
        IconAction(
            R.drawable.ic_delete, stringResource(R.string.delete_forever_named, ref.name),
            { viewModel.open(Dialog.DeleteForever(ref)) }, enabled,
        )
    }
}
