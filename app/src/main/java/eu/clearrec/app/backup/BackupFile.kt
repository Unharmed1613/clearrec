package eu.clearrec.app.backup

import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val INDEX = "backup.json"
private const val RECORDINGS = "recordings/"
private const val APP = "clearrec"
private const val FORMAT = 1
private const val MAX_INDEX_BYTES = 32 * 1024 * 1024

/** The file is no backup of clearrec, or it is damaged or cut off. */
internal class BadBackupException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** It was made by a later version of the app. */
internal class NewerBackupException : IOException("Newer backup")

/** [done] of [total] bytes. */
internal typealias OnProgress = (done: Long, total: Long) -> Unit

/** How many recordings were handled, how many were there already, and how many are missing. */
internal data class Tally(val done: Int = 0, val present: Int = 0, val failed: Int = 0)

/**
 * The backup file: a ZIP with the recordings in their folders, readable without the app. The first
 * entry lists them, so that a file that was cut off is noticed.
 */
internal object BackupFile {
    /** [positions] by uri. [output] is closed. */
    suspend fun write(
        output: OutputStream, store: RecordingStore, entries: List<RecordingEntry>, sortOrder: String?,
        positions: Map<String, Long>, onProgress: OnProgress = { _, _ -> },
    ): Tally {
        val total = entries.sumOf { it.sizeBytes }
        var done = 0L
        var tally = Tally()
        ZipOutputStream(output.buffered()).use { zip ->
            // Audio hardly gets smaller, only silence does.
            zip.setLevel(Deflater.BEST_SPEED)
            zip.putNextEntry(ZipEntry(INDEX))
            zip.write(index(entries, sortOrder, positions).toByteArray())
            zip.closeEntry()
            for (entry in entries) {
                val file = try {
                    store.openListed(entry)
                } catch (e: StorageException) {
                    // One that cannot be read must not keep the others from being saved.
                    if (e.error == StorageError.LOCATION_GONE) throw e
                    tally = tally.copy(failed = tally.failed + 1)
                    continue
                }
                file.use {
                    zip.putNextEntry(ZipEntry(RECORDINGS + BackupPath.of(entry.ref)).apply { time = entry.modified.toEpochMilli() })
                    FileInputStream(it.fileDescriptor).copyChecked(zip) { bytes ->
                        done += bytes
                        onProgress(done, total)
                    }
                    zip.closeEntry()
                }
                tally = tally.copy(done = tally.done + 1)
            }
        }
        return tally
    }

    /** What is there already stays as it is. [onRestored] gets the saved position of a new recording. [input] is closed. */
    suspend fun read(
        input: InputStream, restorer: Restorer, onProgress: OnProgress = { _, _ -> },
        onExtras: suspend (sortOrder: String?) -> Unit = {}, onRestored: suspend (RecordingRef, positionMs: Long) -> Unit = { _, _ -> },
    ): Tally = try {
        ZipInputStream(input.buffered()).use { zip -> read(zip, restorer, onProgress, onExtras, onRestored) }
    } catch (e: ZipException) {
        throw BadBackupException("Damaged", e)
    } catch (e: java.io.EOFException) {
        throw BadBackupException("Cut off", e)
    }

    private suspend fun read(
        zip: ZipInputStream, restorer: Restorer, onProgress: OnProgress,
        onExtras: suspend (String?) -> Unit, onRestored: suspend (RecordingRef, Long) -> Unit,
    ): Tally {
        if (zip.nextEntry?.name != INDEX) throw BadBackupException("No index")
        val (sortOrder, listed) = parseIndex(zip)
        val total = listed.values.sumOf { it.size }
        var done = 0L
        var tally = Tally()
        val missing = listed.keys.toMutableSet()
        val items = listed.mapNotNull { (text, item) -> BackupPath.parse(text)?.let { text to Item(it, item.size) } }
        val present = restorer.present(items.map { it.second }).mapTo(mutableSetOf()) { items[it].first }
        while (true) {
            val name = zip.nextEntry?.name ?: break
            if (!name.startsWith(RECORDINGS)) continue
            val text = name.removePrefix(RECORDINGS)
            val item = listed[text] ?: continue
            val path = BackupPath.parse(text) ?: continue
            missing -= text
            if (text in present) {
                done += item.size
                onProgress(done, total)
                tally = tally.copy(present = tally.present + 1)
                continue
            }
            // Reading to the end checks the checksum.
            val ref = restorer.restore(path, item.modified) { output ->
                var left = item.size
                zip.copyChecked(output) { bytes ->
                    left -= bytes
                    // It could be made to fill the whole phone.
                    if (left < 0) throw BadBackupException("Larger than listed")
                    done += bytes
                    onProgress(done, total)
                }
                if (left > 0) throw BadBackupException("Smaller than listed")
            }
            onRestored(ref, item.positionMs)
            tally = tally.copy(done = tally.done + 1)
        }
        // Only now, so that a damaged file changes no settings.
        onExtras(sortOrder)
        return tally.copy(failed = missing.size)
    }

    private class Listed(val size: Long, val modified: Instant, val positionMs: Long)

    private fun index(entries: List<RecordingEntry>, sortOrder: String?, positions: Map<String, Long>): String {
        val recordings = JSONArray()
        for (entry in entries) {
            recordings.put(
                JSONObject()
                    .put("path", BackupPath.of(entry.ref).toString())
                    .put("size", entry.sizeBytes)
                    .put("modified", entry.modified.toEpochMilli())
                    .put("position", positions[entry.ref.uri.toString()] ?: 0L),
            )
        }
        return JSONObject().put("app", APP).put("format", FORMAT).put("sortOrder", sortOrder)
            .put("recordings", recordings).toString()
    }

    private fun parseIndex(input: InputStream): Pair<String?, Map<String, Listed>> = try {
        val json = JSONObject(input.readLimited(MAX_INDEX_BYTES))
        if (json.optString("app") != APP) throw BadBackupException("Of another app")
        if (json.getInt("format") > FORMAT) throw NewerBackupException()
        val recordings = json.getJSONArray("recordings")
        val listed = (0 until recordings.length()).map(recordings::getJSONObject).associate {
            it.getString("path") to
                Listed(it.getLong("size"), Instant.ofEpochMilli(it.getLong("modified")), it.optLong("position"))
        }
        json.optString("sortOrder").ifEmpty { null } to listed
    } catch (e: JSONException) {
        throw BadBackupException("Unreadable index", e)
    }

    private fun InputStream.readLimited(most: Int): String {
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) return bytes.toString("UTF-8")
            bytes.write(buffer, 0, count)
            if (bytes.size() > most) throw BadBackupException("Index too long")
        }
    }
}
