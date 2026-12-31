package eu.clearrec.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.clearrec.app.R
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.ui.theme.LocalClearColors

const val DISABLED_ALPHA = 0.38f

/** [label] is what TalkBack says. */
@Composable
fun IconAction(@DrawableRes icon: Int, label: String, onClick: () -> Unit, enabled: Boolean = true) =
    IconButton(onClick, Modifier.size(48.dp).alpha(if (enabled) 1f else DISABLED_ALPHA), enabled) {
        Icon(painterResource(icon), label, tint = LocalClearColors.current.heading)
    }

@Composable
fun RoundButton(
    label: String,
    onClick: () -> Unit,
    size: Dp,
    modifier: Modifier = Modifier,
    color: Color = LocalClearColors.current.action,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) = Box(
    modifier
        .size(size)
        .alpha(if (enabled) 1f else DISABLED_ALPHA)
        .clip(CircleShape)
        .background(color)
        .clickable(enabled, role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
) { content() }

/** A recording runs from left to right in every language, and so does all that belongs to its waveform. */
@Composable
fun LeftToRight(content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, content = content)

/**
 * [name], or several below each other, within text from right to left: "2026-12-20 14-32" would otherwise
 * show the time before the date.
 */
@Composable
fun shownName(name: String): String =
    if (LocalLayoutDirection.current == LayoutDirection.Rtl) name.lines().joinToString("\n") { "\u2068$it\u2069" } else name

/** The same for a field: what is typed decides the direction, and a date alone runs from left to right. */
@Composable
fun typedNameStyle(): TextStyle = LocalTextStyle.current.copy(textDirection = TextDirection.ContentOrLtr)

/** A screen's name with the way back. */
@Composable
fun TopBar(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}) = Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    IconAction(R.drawable.ic_back, stringResource(R.string.back), onBack)
    Text(
        shownName(title), Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
        color = LocalClearColors.current.heading, fontSize = 20.sp,
    )
    actions()
}

/** The name of a folder as it is shown; the storage location is called like the app. */
@Composable
fun folderLabel(folder: FolderPath): String =
    if (folder.isRoot) stringResource(R.string.app_name) else folder.name
