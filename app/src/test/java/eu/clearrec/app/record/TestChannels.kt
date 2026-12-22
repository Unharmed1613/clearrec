package eu.clearrec.app.record

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel

fun File.channel(): FileChannel = RandomAccessFile(this, "rw").channel

/** A real file that behaves like one on a full disk, cannot be forced, or reports a wrong size. */
class LimitedChannel(
    private val file: FileChannel,
    private val limit: Long = Long.MAX_VALUE,
    private val canForce: Boolean = true,
    private val reportedSize: Long? = null,
) : FileChannel() {
    var forces = 0

    override fun write(src: ByteBuffer, position: Long): Int {
        val room = (limit - position).coerceAtLeast(0)
        if (room == 0L) throw IOException("No space left on device")
        val count = minOf(room, src.remaining().toLong()).toInt()
        val part = src.duplicate().apply { limit(position() + count) }
        file.write(part, position)
        src.position(src.position() + count)
        return count
    }

    override fun force(metaData: Boolean) {
        forces++
        if (!canForce) throw IOException("Invalid argument")
        file.force(metaData)
    }

    override fun size() = reportedSize ?: file.size()
    override fun read(dst: ByteBuffer, position: Long) = file.read(dst, position)
    override fun implCloseChannel() = file.close()

    override fun read(dst: ByteBuffer) = throw UnsupportedOperationException()
    override fun read(dsts: Array<ByteBuffer>, offset: Int, length: Int) = throw UnsupportedOperationException()
    override fun write(src: ByteBuffer) = throw UnsupportedOperationException()
    override fun write(srcs: Array<ByteBuffer>, offset: Int, length: Int) = throw UnsupportedOperationException()
    override fun position() = throw UnsupportedOperationException()
    override fun position(newPosition: Long) = throw UnsupportedOperationException()
    override fun truncate(size: Long) = throw UnsupportedOperationException()
    override fun transferTo(position: Long, count: Long, target: WritableByteChannel) =
        throw UnsupportedOperationException()
    override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long) =
        throw UnsupportedOperationException()
    override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer =
        throw UnsupportedOperationException()
    override fun lock(position: Long, size: Long, shared: Boolean): FileLock = throw UnsupportedOperationException()
    override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock = throw UnsupportedOperationException()
}
