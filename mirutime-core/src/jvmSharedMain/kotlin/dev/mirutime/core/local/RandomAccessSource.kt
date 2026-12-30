package dev.mirutime.core.local

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Positional reads over a book, so parsers need neither a private copy nor the whole file in RAM. */
interface RandomAccessSource : Closeable {
    val size: Long

    /** Returns the number of bytes read, or -1 at the end. */
    fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int

    /** A fresh sequential view. Closing it does not close the source. */
    fun stream(start: Long = 0, length: Long = size - start): InputStream = object : InputStream() {
        private var position = start
        private val end = start + length

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val left = end - position
            if (left <= 0) return -1
            val n = this@RandomAccessSource.read(position, into, offset, minOf(length.toLong(), left).toInt())
            if (n > 0) position += n
            return n
        }
    }
}

/** [owner] closes whatever the channel came from (a file or a SAF descriptor). */
class ChannelSource(
    private val channel: FileChannel,
    private val owner: Closeable,
) : RandomAccessSource {
    override val size: Long = channel.size()

    override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int =
        channel.read(ByteBuffer.wrap(into, offset, length), position)

    override fun close() = owner.close()
}

/** For providers that only offer a stream (some cloud storage). */
class BytesSource(private val bytes: ByteArray) : RandomAccessSource {
    override val size: Long = bytes.size.toLong()

    override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val n = minOf(length.toLong(), size - position).toInt()
        System.arraycopy(bytes, position.toInt(), into, offset, n)
        return n
    }

    override fun stream(start: Long, length: Long): InputStream =
        ByteArrayInputStream(bytes, start.toInt(), length.toInt())

    override fun close() = Unit
}

fun fileSource(file: File): RandomAccessSource {
    val handle = RandomAccessFile(file, "r")
    return ChannelSource(handle.channel, handle)
}
