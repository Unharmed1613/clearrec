package eu.clearrec.app.core

import java.time.Instant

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
