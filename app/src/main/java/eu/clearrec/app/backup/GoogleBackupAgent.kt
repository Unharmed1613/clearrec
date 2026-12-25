package eu.clearrec.app.backup

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.app.backup.BackupManager
import android.app.backup.FullBackupDataOutput
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException

/**
 * The backup Android keeps in the user's Google account: only the settings, and only if switched on
 * in the app. Recordings are far beyond the 25 MB Android allows. A direct transfer to a new phone is
 * no matter of Google and always happens. What belongs where is in the XML rules.
 *
 * Runs without [eu.clearrec.app.ClearRecApp]. So the choice is told by files, not by the settings.
 */
class GoogleBackupAgent : BackupAgent() {
    override fun onFullBackup(data: FullBackupDataOutput) {
        val isTransfer = Build.VERSION.SDK_INT >= 28 && data.transportFlags and FLAG_DEVICE_TO_DEVICE_TRANSFER != 0
        when {
            isTransfer || GoogleBackup.isOn(this) -> super.onFullBackup(data)
            // Takes the place of the settings that Google still has.
            GoogleBackup.offMark(this).exists() -> fullBackupFile(GoogleBackup.offMark(this), data)
        }
    }

    // Only for the other kind of backup, which the app does not use.
    override fun onBackup(old: ParcelFileDescriptor?, data: BackupDataOutput?, new: ParcelFileDescriptor?) = Unit
    override fun onRestore(data: BackupDataInput?, version: Int, new: ParcelFileDescriptor?) = Unit
}

object GoogleBackup {
    private fun onMark(context: Context) = File(context.filesDir, "google-backup-on")

    /** Only exists after it was on. */
    internal fun offMark(context: Context) = File(context.filesDir, "google-backup-off")

    fun isOn(context: Context): Boolean = onMark(context).exists()

    /** Throws [IOException]. */
    fun set(context: Context, on: Boolean) {
        val (new, old) = if (on) onMark(context) to offMark(context) else offMark(context) to onMark(context)
        if (!new.exists() && !new.createNewFile()) throw IOException("Not saved")
        if (old.exists() && !old.delete()) {
            new.delete()
            throw IOException("Not saved")
        }
        BackupManager.dataChanged(context.packageName)
    }
}
