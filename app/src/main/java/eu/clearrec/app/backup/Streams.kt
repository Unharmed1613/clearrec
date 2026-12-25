package eu.clearrec.app.backup

import android.os.ParcelFileDescriptor
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream

private const val BUFFER_BYTES = 64 * 1024

/** Stops when the coroutine is cancelled. [onBytes] gets the size of each piece. */
internal suspend fun InputStream.copyChecked(output: OutputStream, onBytes: (Int) -> Unit = {}) {
    val context = currentCoroutineContext()
    val buffer = ByteArray(BUFFER_BYTES)
    while (true) {
        context.ensureActive()
        val count = read(buffer)
        if (count < 0) return
        output.write(buffer, 0, count)
        onBytes(count)
    }
}

/** Fails if it no longer has the size it was listed with, for example because it was still being recorded then. */
internal suspend fun RecordingStore.openListed(entry: RecordingEntry): ParcelFileDescriptor {
    val file = openRead(entry.ref)
    val size = file.statSize
    // Less than 0: it does not say.
    if (size < 0 || size == entry.sizeBytes) return file
    file.close()
    throw StorageException(StorageError.CHANGED)
}
