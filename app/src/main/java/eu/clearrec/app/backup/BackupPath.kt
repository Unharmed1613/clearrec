package eu.clearrec.app.backup

import eu.clearrec.app.core.sanitizeName
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import java.text.Normalizer

private const val EXTENSION = ".wav"

/** For comparing names. File systems and clouds may or may not tell upper from lower case, and some write umlauts in another way. */
internal fun folded(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFC).lowercase()

/** Where a recording is in a backup: its folder and file name, relative to the storage location. */
internal data class BackupPath(val folder: FolderPath, val name: String) {
    override fun toString() = (folder + (name + EXTENSION)).toString()

    companion object {
        fun of(ref: RecordingRef) = BackupPath(ref.folder, ref.name)

        /**
         * Null if it is no recording. Backups come from outside, so nothing may lead out of the
         * storage location or into a hidden folder like the trash.
         */
        fun parse(text: String): BackupPath? {
            if (!text.endsWith(EXTENSION, ignoreCase = true)) return null
            val parts = text.dropLast(EXTENSION.length).split('/').map { safe(it) ?: return null }
            return BackupPath(FolderPath(parts.dropLast(1)), parts.last())
        }

        private fun safe(part: String): String? {
            val isSafe = part.isNotBlank() && !part.startsWith(".") && part.none { it == '\\' || it.isISOControl() }
            return if (isSafe) part else sanitizeName(part)
        }
    }
}
