package eu.clearrec.app

import android.net.Uri
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef

sealed interface Screen {
    data class Library(val folder: FolderPath) : Screen
    data object Recording : Screen
    data class Player(val ref: RecordingRef) : Screen
    data class Trim(val ref: RecordingRef) : Screen
    data object Trash : Screen
    data object Backup : Screen
    data object Info : Screen
}

/** What it is about, if that is a single recording. */
val Screen.ref: RecordingRef?
    get() = when (this) {
        is Screen.Player -> ref
        is Screen.Trim -> ref
        else -> null
    }

/**
 * Where the user is. [folder] is the one seen last; new recordings go there. [query] is what is
 * searched for in it and below, null if there is no search. It is kept while something found is open.
 */
data class AppState(
    val screen: Screen = Screen.Library(FolderPath.ROOT),
    val folder: FolderPath = (screen as? Screen.Library)?.folder ?: FolderPath.ROOT,
    val query: String? = null,
) {
    /** Opening a folder or recording something ends a search. */
    fun at(screen: Screen) = AppState(
        screen, (screen as? Screen.Library)?.folder ?: folder,
        query.takeIf { screen !is Screen.Library && screen != Screen.Recording },
    )

    fun search(query: String?) = copy(query = query)

    /** One level up, or back to the search; null closes the app. */
    fun back(): AppState? = when (screen) {
        is Screen.Library -> when {
            query != null -> search(null)
            folder.isRoot -> null
            else -> at(Screen.Library(folder.parent))
        }
        is Screen.Player -> if (query != null) toFolder() else at(Screen.Library(screen.ref.folder))
        is Screen.Trim -> at(Screen.Player(screen.ref))
        Screen.Recording, Screen.Trash, Screen.Backup, Screen.Info -> toFolder()
    }

    private fun toFolder() = copy(screen = Screen.Library(folder))

    fun save(): ArrayList<String> = arrayListOf(folder.toString()).apply {
        when (screen) {
            is Screen.Library -> add(LIBRARY)
            Screen.Recording -> add(RECORDING)
            Screen.Trash -> add(TRASH)
            Screen.Backup -> add(BACKUP)
            Screen.Info -> add(INFO)
            is Screen.Player -> {
                add(PLAYER)
                addAll(screen.ref.save())
            }
            is Screen.Trim -> {
                add(TRIM)
                addAll(screen.ref.save())
            }
        }
        if (query != null) add(QUERY + query)
    }

    companion object {
        private const val LIBRARY = "library"
        private const val RECORDING = "recording"
        private const val TRASH = "trash"
        private const val BACKUP = "backup"
        private const val INFO = "info"
        private const val PLAYER = "player"
        private const val TRIM = "trim"
        private const val QUERY = "?"

        /** [saved] is null at the first start. */
        fun restore(saved: List<String>?): AppState {
            if (saved == null) return AppState()
            val folder = FolderPath.parse(saved[0])
            val screen = when (saved[1]) {
                RECORDING -> Screen.Recording
                TRASH -> Screen.Trash
                BACKUP -> Screen.Backup
                INFO -> Screen.Info
                PLAYER -> Screen.Player(recordingRef(saved.drop(2)))
                TRIM -> Screen.Trim(recordingRef(saved.drop(2)))
                else -> Screen.Library(folder)
            }
            // No uri begins like that.
            val query = saved.drop(2).lastOrNull()?.takeIf { it.startsWith(QUERY) }?.removePrefix(QUERY)
            return AppState(screen, folder, query)
        }
    }
}

/** What is to be kept of a recording, and which content of its file that was chosen for. */
data class TrimSelection(val durationMs: Long, val sizeBytes: Long, val modified: Long, val range: TrimRange) {
    val isWhole: Boolean get() = range.startMs == 0L && range.endMs == durationMs

    fun fits(entry: RecordingEntry) = sizeBytes == entry.sizeBytes && modified == entry.modified.toEpochMilli()

    fun save(): LongArray = longArrayOf(durationMs, sizeBytes, modified, range.startMs, range.endMs)

    companion object {
        fun wholeOf(entry: RecordingEntry) = TrimSelection(
            entry.durationMs, entry.sizeBytes, entry.modified.toEpochMilli(), TrimRange(0, entry.durationMs),
        )

        fun restore(saved: LongArray) = TrimSelection(saved[0], saved[1], saved[2], TrimRange(saved[3], saved[4]))
    }
}

fun RecordingRef.save(): ArrayList<String> = arrayListOf(folder.toString(), name, uri.toString())

fun recordingRef(saved: List<String>) = RecordingRef(FolderPath.parse(saved[0]), saved[1], Uri.parse(saved[2]))
