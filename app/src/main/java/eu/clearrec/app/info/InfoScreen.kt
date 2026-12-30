package eu.clearrec.app.info

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import eu.clearrec.app.R

/** What the info page needs to know about this app. */
data class InfoApp(
    val name: String,
    /** Foreground layer of the adaptive launcher icon. */
    @param:DrawableRes val icon: Int,
    /** Language folders of the app's website, English is "en". */
    val websiteLanguages: Set<String>,
    val libraries: List<InfoLibrary>,
)

/** A library or data source, and the license it comes under. */
data class InfoLibrary(val name: String, val license: InfoLicense)

/** [text] is the license text that ships with the app, so that it can be read offline. */
data class InfoLicense(val name: String, @param:RawRes val text: Int?)

val Apache2 = InfoLicense("Apache License 2.0", R.raw.info_page_apache_2_0)

/** Protocol Buffers, part of AndroidX DataStore. */
val Protobuf = InfoLicense("BSD 3-Clause (Protocol Buffers)", R.raw.info_page_protobuf)

/**
 * The info page all clear apps share. The template is `01 Vorlagen/clear-design/infoseite`: change it there and copy it
 * again with einbauen.py. What belongs to this app only is in InfoApp.kt. [extra] sits between the head and the links.
 */
@Composable
fun InfoScreen(app: InfoApp, onBack: () -> Unit, extra: @Composable () -> Unit = {}) {
    var showLibraries by rememberSaveable { mutableStateOf(false) }
    var license by rememberSaveable { mutableIntStateOf(-1) }
    // Kept up here, so that each page is where it was when the user comes back to it.
    val infoScroll = rememberScrollState()
    val librariesScroll = rememberScrollState()
    val licenses = remember(app) { app.libraries.map { it.license }.distinct().filter { it.text != null } }
    val shown = licenses.getOrNull(license)
    when {
        shown != null -> LicensePage(shown) { license = -1 }
        showLibraries -> LibrariesPage(app, licenses, librariesScroll, { license = it }) { showLibraries = false }
        else -> MainPage(app, infoScroll, extra, { showLibraries = true }, onBack)
    }
}

@Composable
private fun MainPage(
    app: InfoApp, scroll: ScrollState, extra: @Composable () -> Unit, onLibraries: () -> Unit, onBack: () -> Unit,
) {
    val context = LocalContext.current
    val language = stringResource(R.string.info_page_language)
    val links = remember(app, language) { InfoLinks(app.name, language, app.websiteLanguages) }
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    Page(stringResource(R.string.info_page_title), scroll, onBack) {
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            // The icon as the launcher draws it: 72 of the 108 dp of the layer are visible, on white.
            Box(
                Modifier.padding(top = 16.dp).size(88.dp).clip(RoundedCornerShape(22.dp)).background(Color.White),
                contentAlignment = Alignment.Center,
            ) { Image(painterResource(app.icon), contentDescription = null, modifier = Modifier.requiredSize(132.dp)) }
            Text(
                app.name, Modifier.padding(top = 16.dp, start = 20.dp, end = 20.dp),
                color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                stringResource(R.string.info_page_version, version), Modifier.padding(horizontal = 20.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge,
            )
            DeveloperLink(links.developer)
        }
        extra()
        LinkRow(stringResource(R.string.info_page_feedback), links.feedback)
        LinkRow(stringResource(R.string.info_page_help), links.help)
        LinkRow(stringResource(R.string.info_page_changelog), links.changelog)
        LinkRow(stringResource(R.string.info_page_recommend), links.recommend)
        Heading(stringResource(R.string.info_page_website))
        LinkRow(app.name, links.website)
        LinkRow("clearapps.eu", links.clearapps)
        Heading(stringResource(R.string.info_page_legal))
        LinkRow(stringResource(R.string.info_page_privacy), links.privacy)
        LinkRow(stringResource(R.string.info_page_imprint), links.imprint)
        LinkRow(stringResource(R.string.info_page_terms), links.terms)
        Heading(stringResource(R.string.info_page_license))
        Paragraph(stringResource(R.string.info_page_license_text))
        LinkRow(stringResource(R.string.info_page_source), links.source)
        PageRow(stringResource(R.string.info_page_libraries), R.drawable.info_page_next, onLibraries)
    }
}

@Composable
private fun LibrariesPage(
    app: InfoApp, licenses: List<InfoLicense>, scroll: ScrollState, onLicense: (Int) -> Unit, onBack: () -> Unit,
) {
    Page(stringResource(R.string.info_page_libraries), scroll, onBack) {
        app.libraries.forEach { library ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text(library.name, color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.bodyLarge)
                Text(
                    library.license.name, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (licenses.isNotEmpty()) Heading(stringResource(R.string.info_page_license_texts))
        licenses.forEachIndexed { index, license -> PageRow(license.name, R.drawable.info_page_next) { onLicense(index) } }
    }
}

@Composable
private fun LicensePage(license: InfoLicense, onBack: () -> Unit) {
    val resources = LocalResources.current
    val paragraphs = remember(license) {
        license.text?.let { id -> licenseParagraphs(resources.openRawResource(id).bufferedReader().use { it.readText() }) }.orEmpty()
    }
    Page(license.name, rememberScrollState(), onBack) { paragraphs.forEach { Paragraph(it) } }
}

/** The file breaks its lines for a wide page; the screen breaks them anew. Only a bullet keeps the line to itself. */
internal fun licenseParagraphs(raw: String): List<String> = raw.replace("\r\n", "\n")
    .split(Regex("\\n\\s*\\n"))
    .map { it.trim().replace(Regex("\\s*\\n\\s*(?=\\* )"), "\n").replace(Regex("[ \\t]*\\n(?!\\* )\\s*"), " ") }
    .filter { it.isNotEmpty() }

@Composable
private fun Page(title: String, scroll: ScrollState, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(
                    painterResource(R.drawable.info_page_back), stringResource(R.string.info_page_back),
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
            Text(
                title, Modifier.padding(horizontal = 8.dp).semantics { heading() },
                color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.titleLarge,
            )
        }
        Column(Modifier.fillMaxSize().verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally) {
            // On tablets and in landscape the arrows stay close to their labels.
            Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(bottom = 24.dp), content = content)
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text, Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 4.dp).semantics { heading() },
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall,
    )
}

@Composable
private fun Paragraph(text: String) {
    Text(
        text, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun DeveloperLink(url: String) {
    val open = rememberOpen(url)
    Row(
        Modifier.clip(RoundedCornerShape(24.dp)).clickable(role = Role.Button, onClick = open)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.info_page_developed_by), Modifier.weight(1f, fill = false), textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyLarge,
        )
        Icon(painterResource(R.drawable.info_page_open), null, Modifier.size(18.dp), MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun LinkRow(label: String, url: String) = PageRow(label, R.drawable.info_page_open, rememberOpen(url))

@Composable
private fun PageRow(label: String, @DrawableRes icon: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp).padding(horizontal = 20.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onBackground,
            style = MaterialTheme.typography.bodyLarge,
        )
        Icon(painterResource(icon), null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The browser opens the page, so the app needs no internet permission. Without a browser nothing happens. */
@Composable
private fun rememberOpen(url: String): () -> Unit {
    val handler = LocalUriHandler.current
    return remember(handler, url) { { runCatching { handler.openUri(url) } } }
}
