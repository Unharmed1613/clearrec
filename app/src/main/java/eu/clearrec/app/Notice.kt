package eu.clearrec.app

import androidx.annotation.StringRes
import eu.clearrec.app.backup.BackupProblem
import eu.clearrec.app.backup.BackupTask
import eu.clearrec.app.cloud.CloudError
import eu.clearrec.app.play.PlaybackProblem
import eu.clearrec.app.record.FailReason
import eu.clearrec.app.storage.LocationProblem
import eu.clearrec.app.storage.StorageError

/** Something the user has to be told, one at a time. */
sealed interface Notice {
    /** [keptName]: a recording was to be named and still has this name. */
    data class StorageFailed(val error: StorageError, val keptName: String? = null) : Notice

    /** Of [total] recordings that were to be changed, [failed] were not. [error] is the last one. */
    data class SomeFailed(val failed: Int, val total: Int, val error: StorageError) : Notice
    data class RecordingFailed(val reason: FailReason) : Notice
    data class NotPlayable(val name: String, val problem: PlaybackProblem) : Notice
    data class Location(val problem: LocationProblem) : Notice

    /** [bySystem]: at least one of the recordings was ended by Android. */
    data class Rescued(val names: List<String>, val bySystem: Boolean) : Notice

    /** Trimming was interrupted. The originals were not replaced, but another app may have changed them. */
    data class NotTrimmed(val names: List<String>) : Notice

    /** No small copy of the recording could be made, so nothing was shared. */
    data class NotShrunk(val name: String) : Notice

    /** More than the [most] that can be shared at once. */
    data class TooManyToShare(val most: Int) : Notice
    data object ShareMenuFailed : Notice
    data class PermissionMissing(val access: Access) : Notice
    data object FolderNotEmpty : Notice

    /** The provider of the chosen folder gives no lasting access. */
    data object FolderRefused : Notice
    data object LocationLocked : Notice
    data object LocationLockedByTrim : Notice
    data object NoFolderPicker : Notice

    data class BackupFailed(val task: BackupTask, val problem: BackupProblem) : Notice

    /** Null: it did not work, but the service gave no reason the user could do something about. */
    data class NotConnected(val error: CloudError?) : Notice
    data object NoFilePicker : Notice
    data object NoBrowser : Notice
}

enum class Access {
    MICROPHONE,

    /** Up to Android 10, for everything. */
    STORAGE,

    /** Since Android 11, for recordings of an earlier installation. */
    OLD_RECORDINGS,
}

enum class NoticeAction { CHOOSE_FOLDER, APP_SETTINGS }

/** [args] go into [text]. [reason] is said after it. */
data class NoticeText(
    @param:StringRes val title: Int,
    @param:StringRes val text: Int,
    val action: NoticeAction? = null,
    val args: List<Any> = emptyList(),
    @param:StringRes val reason: Int? = null,
)

fun Notice.text(): NoticeText = when (this) {
    is Notice.StorageFailed -> error.text().let {
        // What is no longer there keeps no name.
        if (keptName == null || error == StorageError.NOT_FOUND) it else it.copy(title = R.string.not_renamed)
    }
    is Notice.SomeFailed -> error.text().let {
        val title = if (failed == total) R.string.failed else R.string.some_failed_title
        NoticeText(title, R.string.some_failed, it.action, listOf(failed, total), reason = it.text)
    }
    is Notice.RecordingFailed -> reason.text()
    is Notice.NotPlayable -> when (problem) {
        PlaybackProblem.MISSING -> NoticeText(R.string.not_playable, R.string.playback_missing, args = listOf(name))
        PlaybackProblem.UNREADABLE -> NoticeText(R.string.not_playable, R.string.playback_unreadable, args = listOf(name))
        PlaybackProblem.UNPLAYABLE -> NoticeText(R.string.not_playable, R.string.playback_unplayable, args = listOf(name))
    }
    is Notice.Location -> when (problem) {
        LocationProblem.UNREACHABLE ->
            NoticeText(R.string.location_unreachable_title, R.string.location_unreachable, NoticeAction.CHOOSE_FOLDER)
        LocationProblem.ACCESS_LOST ->
            NoticeText(R.string.location_lost_title, R.string.location_lost, NoticeAction.CHOOSE_FOLDER)
    }
    is Notice.Rescued -> {
        val text = if (names.size == 1) {
            NoticeText(R.string.rescued_title, R.string.rescued_one, args = listOf(names.single()))
        } else {
            NoticeText(R.string.rescued_title, R.string.rescued_many, args = listOf(names.joinToString("\n")))
        }
        if (bySystem) text.copy(action = NoticeAction.APP_SETTINGS, reason = R.string.rescued_by_system) else text
    }
    is Notice.NotTrimmed ->
        if (names.size == 1) {
            NoticeText(R.string.not_trimmed_title, R.string.not_trimmed_one, args = listOf(names.single()))
        } else {
            NoticeText(R.string.not_trimmed_title, R.string.not_trimmed_many, args = listOf(names.joinToString("\n")))
        }
    is Notice.NotShrunk -> NoticeText(R.string.not_shared, R.string.not_shrunk, args = listOf(name))
    is Notice.TooManyToShare -> NoticeText(R.string.not_shared, R.string.too_many_to_share, args = listOf(most))
    Notice.ShareMenuFailed -> NoticeText(R.string.not_shared, R.string.share_menu_failed)
    is Notice.PermissionMissing -> when (access) {
        Access.MICROPHONE ->
            NoticeText(R.string.no_microphone_title, R.string.no_microphone, NoticeAction.APP_SETTINGS)
        Access.STORAGE -> NoticeText(R.string.no_storage_title, R.string.no_storage, NoticeAction.APP_SETTINGS)
        Access.OLD_RECORDINGS ->
            NoticeText(R.string.old_hidden_title, R.string.old_hidden, NoticeAction.APP_SETTINGS)
    }
    Notice.FolderNotEmpty -> NoticeText(R.string.folder_not_empty_title, R.string.folder_not_empty)
    Notice.FolderRefused ->
        NoticeText(R.string.folder_refused_title, R.string.folder_refused, NoticeAction.CHOOSE_FOLDER)
    Notice.LocationLocked -> NoticeText(R.string.storage_location, R.string.location_locked)
    Notice.LocationLockedByTrim -> NoticeText(R.string.storage_location, R.string.location_locked_by_trim)
    Notice.NoFolderPicker -> NoticeText(R.string.storage_location, R.string.no_folder_picker)
    is Notice.BackupFailed -> {
        val title = when (task) {
            BackupTask.EXPORT if problem == BackupProblem.NotEmpty || problem == BackupProblem.Nothing -> R.string.not_backed_up_title
            BackupTask.EXPORT, BackupTask.UPLOAD -> R.string.backup_failed_title
            BackupTask.IMPORT, BackupTask.DOWNLOAD -> R.string.restore_failed_title
        }
        problem.text().copy(title = title)
    }
    is Notice.NotConnected -> NoticeText(
        R.string.not_connected_title, if (error == CloudError.OFFLINE) R.string.cloud_offline else R.string.not_connected,
    )
    Notice.NoFilePicker -> NoticeText(R.string.backup, R.string.no_file_picker)
    Notice.NoBrowser -> NoticeText(R.string.not_connected_title, R.string.no_browser)
}

/** The title is that of the notice. */
private fun BackupProblem.text(): NoticeText = when (this) {
    is BackupProblem.Storage -> error.text()
    is BackupProblem.InCloud -> NoticeText(R.string.failed, error.text())
    BackupProblem.File -> NoticeText(R.string.failed, R.string.backup_file_problem)
    BackupProblem.NotEmpty -> NoticeText(R.string.failed, R.string.backup_not_empty)
    BackupProblem.Unreadable -> NoticeText(R.string.failed, R.string.backup_unreadable)
    BackupProblem.Newer -> NoticeText(R.string.failed, R.string.backup_newer)
    BackupProblem.Nothing -> NoticeText(R.string.failed, R.string.backup_nothing)
}

@StringRes
fun CloudError.text(): Int = when (this) {
    CloudError.SIGNED_OUT -> R.string.cloud_signed_out
    CloudError.OFFLINE -> R.string.cloud_offline
    CloudError.FULL -> R.string.cloud_full
    CloudError.FAILED -> R.string.cloud_failed
}

fun StorageError.text(): NoticeText = when (this) {
    StorageError.NO_ACCESS -> NoticeText(R.string.failed, R.string.storage_no_access, NoticeAction.CHOOSE_FOLDER)
    StorageError.NOT_FOUND -> NoticeText(R.string.failed, R.string.storage_not_found)
    StorageError.LOCATION_GONE ->
        NoticeText(R.string.failed, R.string.storage_location_gone, NoticeAction.CHOOSE_FOLDER)
    StorageError.IN_USE -> NoticeText(R.string.failed, R.string.storage_in_use)
    StorageError.CHANGED -> NoticeText(R.string.failed, R.string.storage_changed)
    StorageError.TRIM_BLOCKS -> NoticeText(R.string.trim_unfinished_title, R.string.trim_blocks_folder)
    StorageError.CANNOT_RENAME -> NoticeText(R.string.failed, R.string.storage_cannot_rename)
    StorageError.TRIM_UNFINISHED -> NoticeText(R.string.trim_unfinished_title, R.string.trim_unfinished)
    StorageError.STORAGE_FULL -> NoticeText(R.string.failed, R.string.storage_full)
    StorageError.FAILED -> NoticeText(R.string.failed, R.string.storage_failed)
}

private fun FailReason.text(): NoticeText = when (this) {
    FailReason.MIC_BUSY -> NoticeText(R.string.recording_ended, R.string.recording_mic_busy)
    FailReason.STORAGE_FULL -> NoticeText(R.string.recording_ended, R.string.recording_storage_full)
    FailReason.STORAGE_GONE -> NoticeText(R.string.recording_ended, R.string.recording_storage_gone)
    FailReason.LOCATION_UNREACHABLE ->
        NoticeText(R.string.location_unreachable_title, R.string.recording_unreachable)
    FailReason.PERMISSION ->
        NoticeText(R.string.recording_not_possible, R.string.recording_not_allowed, NoticeAction.APP_SETTINGS)
    FailReason.FAILED -> NoticeText(R.string.recording_ended, R.string.recording_failed)
}
