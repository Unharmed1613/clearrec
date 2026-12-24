package eu.clearrec.app.share

import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID

private const val EXTENSION = ".m4a"

/** The other app may read what it was given much later. */
private val KEPT: Duration = Duration.ofHours(24)

/** Small copies in [dir] that were made for sharing. Each batch has a folder named after its time. */
class SharedFiles(private val dir: File, private val now: () -> Instant = Instant::now) {
    /**
     * One empty file place per name, each in a folder of its own, so that equal names do not clash.
     * Old batches make room first.
     */
    fun newBatch(names: List<String>): List<File> {
        purge()
        val batch = File(dir, "${now().toEpochMilli()}-${UUID.randomUUID()}")
        return names.mapIndexed { index, name ->
            val folder = File(batch, "$index")
            Files.createDirectories(folder.toPath())
            File(folder, name + EXTENSION)
        }
    }

    fun discard(batch: List<File>) {
        batch.firstOrNull()?.parentFile?.parentFile?.deleteRecursively()
    }

    /** Deletes batches older than 24 hours, and those from the future, made while the clock was wrong. */
    fun purge() {
        for (batch in dir.listFiles().orEmpty()) {
            val madeAt = batch.name.substringBefore('-').toLongOrNull()?.let(Instant::ofEpochMilli)
            if (madeAt == null || Duration.between(madeAt, now()).abs() > KEPT) batch.deleteRecursively()
        }
    }
}
