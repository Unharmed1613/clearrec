package eu.clearrec.app.core

import java.text.Normalizer
import java.time.Instant
import java.util.Locale

enum class SortOrder { DATE, NAME, LENGTH }

/** What sorting and searching need of a recording. */
data class Listed(val name: String, val modified: Instant, val durationMs: Long)

/** [names] compares as the user's language does. */
fun SortOrder.comparator(names: Comparator<String>): Comparator<Listed> {
    val newestFirst = compareByDescending<Listed> { it.modified }.thenByDescending { it.name }
    return when (this) {
        SortOrder.DATE -> newestFirst
        SortOrder.NAME -> compareBy<Listed, String>(names) { it.name }.then(newestFirst)
        // An unknown length is 0 and so comes last.
        SortOrder.LENGTH -> compareByDescending<Listed> { it.durationMs }.then(newestFirst)
    }
}

private val ACCENTS = Regex("\\p{Mn}+")
private val SPACE = Regex("\\s+")

/** Every word of [query] occurs in the name, whatever the case and accents. A blank query matches all. */
fun matches(name: String, query: String): Boolean {
    val plain = name.plain()
    return query.plain().split(SPACE).all { it in plain }
}

private fun String.plain() =
    Normalizer.normalize(this, Normalizer.Form.NFD).replace(ACCENTS, "").lowercase(Locale.ROOT).replace("ß", "ss")
