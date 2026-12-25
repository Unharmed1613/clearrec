package eu.clearrec.app.backup

import android.content.SharedPreferences
import androidx.core.content.edit
import eu.clearrec.app.cloud.CloudError
import eu.clearrec.app.storage.StorageError

private const val FILE = "file"

/** What has to outlive the app: a result the user has not seen, and the file a backup is being written to. */
internal class BackupNotes(private val preferences: SharedPreferences) {
    /** The file that was empty when the backup began; whatever is in it now is from this app. */
    var ownFile: String?
        get() = preferences.getString(FILE, null)
        set(value) = preferences.edit(commit = true) { putString(FILE, value) }

    fun result(): BackupResult? {
        val task = BackupTask.entries.firstOrNull { it.name == preferences.getString("task", null) } ?: return null
        return BackupResult(
            task, preferences.getInt("done", 0), preferences.getInt("present", 0), preferences.getInt("failed", 0),
            preferences.getString("problem", null)?.let(::problemOf),
        )
    }

    fun setResult(result: BackupResult?) = preferences.edit(commit = true) {
        if (result == null) {
            remove("task")
        } else {
            putString("task", result.task.name)
            putInt("done", result.done)
            putInt("present", result.present)
            putInt("failed", result.failed)
            putString("problem", result.problem?.let(::textOf))
        }
    }

    companion object {
        private val simple = listOf(
            BackupProblem.File, BackupProblem.NotEmpty, BackupProblem.Unreadable, BackupProblem.Newer, BackupProblem.Nothing,
        ).associateBy { it.toString() }

        fun textOf(problem: BackupProblem): String = when (problem) {
            is BackupProblem.Storage -> "storage:${problem.error.name}"
            is BackupProblem.InCloud -> "cloud:${problem.error.name}"
            else -> problem.toString()
        }

        /** Something failed in any case, even if a later version no longer knows what. */
        fun problemOf(text: String): BackupProblem {
            val name = text.substringAfter(':')
            return simple[text]
                ?: CloudError.entries.firstOrNull { text == "cloud:$name" && it.name == name }?.let(BackupProblem::InCloud)
                ?: BackupProblem.Storage(StorageError.entries.firstOrNull { it.name == name } ?: StorageError.FAILED)
        }
    }
}
