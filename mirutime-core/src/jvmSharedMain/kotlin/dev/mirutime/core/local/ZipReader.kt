package dev.mirutime.core.local

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException

internal class ZipItem(
    val name: String,
    val size: Long,
    val compressedSize: Long,
    val method: Int,
    val flags: Int,
    val headerOffset: Long,
) {
    val isDirectory: Boolean get() = name.endsWith("/")
}

/**
 * java.util.zip.ZipFile needs a path. This reads the central directory from any
 * [RandomAccessSource], including a SAF descriptor. ZIP64 is supported;
 * split and encrypted archives are not. Closing it closes the source.
 */
internal class ZipReader(private val source: RandomAccessSource) : Closeable {
    val items: Map<String, ZipItem>

    // Bytes in front of the archive (self-extracting files) shift every offset.
    private var shift = 0L

    init {
        items = try {
            readDirectory()
        } catch (e: Throwable) {
            runCatching { source.close() }
            throw e
        }
    }

    private fun bytes(position: Long, length: Int): ByteBuffer {
        if (position < 0 || length < 0 || position + length > source.size) {
            throw ZipException("truncated zip")
        }
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val n = source.read(position + done, out, done, length - done)
            if (n <= 0) throw ZipException("truncated zip")
            done += n
        }
        return ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun readDirectory(): Map<String, ZipItem> {
        val tailLength = minOf(source.size, 22L + 0xFFFF).toInt()
        val tailStart = source.size - tailLength
        val tail = bytes(tailStart, tailLength)
        val at = (tailLength - 22 downTo 0).firstOrNull { tail.getInt(it) == END }
            ?: throw ZipException("not a zip file")
        var count = tail.u16(at + 10).toLong()
        var length = tail.u32(at + 12)
        var offset = tail.u32(at + 16)
        var directoryEnd = tailStart + at
        val locator = directoryEnd - 20
        if (locator >= 0 && bytes(locator, 4).getInt(0) == ZIP64_LOCATOR) {
            var record = bytes(locator, 20).getLong(8)
            // The stored position ignores any prefix; the record usually sits right before the locator.
            if (record < 0 || record + 56 > source.size || bytes(record, 4).getInt(0) != ZIP64_END) {
                record = locator - 56
            }
            val end = bytes(record, 56)
            if (end.getInt(0) != ZIP64_END) throw ZipException("bad zip64 record")
            count = end.getLong(32)
            length = end.getLong(40)
            offset = end.getLong(48)
            directoryEnd = record
        }
        shift = directoryEnd - length - offset
        if (length > MAX_DIRECTORY_BYTES || shift < 0) throw ZipException("bad central directory")
        val directory = bytes(offset + shift, length.toInt())
        val out = LinkedHashMap<String, ZipItem>()
        var p = 0
        var seen = 0L
        while (seen < count) {
            if (p + 46 > directory.capacity() || directory.getInt(p) != CENTRAL) {
                throw ZipException("bad central directory")
            }
            val nameLength = directory.u16(p + 28)
            val extraLength = directory.u16(p + 30)
            val next = p + 46 + nameLength + extraLength + directory.u16(p + 32)
            if (next > directory.capacity()) throw ZipException("bad central directory")
            val name = String(directory.array(), p + 46, nameLength, Charsets.UTF_8)
            var compressed = directory.u32(p + 20)
            var size = directory.u32(p + 24)
            var header = directory.u32(p + 42)
            var extra = p + 46 + nameLength
            val extraEnd = extra + extraLength
            while (extra + 4 <= extraEnd) {
                val fieldLength = directory.u16(extra + 2)
                if (directory.u16(extra) == 1) {
                    // ZIP64 values appear only for the fields that overflowed, in this order.
                    var q = extra + 4
                    if (size == MAX_U32) size = directory.getLong(q).also { q += 8 }
                    if (compressed == MAX_U32) compressed = directory.getLong(q).also { q += 8 }
                    if (header == MAX_U32) header = directory.getLong(q)
                }
                extra += 4 + fieldLength
            }
            out[name] = ZipItem(name, size, compressed, directory.u16(p + 10), directory.u16(p + 8), header)
            p = next
            seen++
        }
        return out
    }

    fun open(item: ZipItem): InputStream {
        if (item.flags and 1 != 0) throw ZipException("encrypted entry: ${item.name}")
        val start = item.headerOffset + shift
        val header = bytes(start, 30)
        if (header.getInt(0) != LOCAL) throw ZipException("bad entry header: ${item.name}")
        val data = start + 30 + header.u16(26) + header.u16(28)
        if (item.compressedSize < 0 || data + item.compressedSize > source.size) {
            throw ZipException("truncated entry: ${item.name}")
        }
        val raw = source.stream(data, item.compressedSize)
        return when (item.method) {
            0 -> raw
            8 -> {
                val inflater = Inflater(true)
                // Raw deflate needs one spare byte after the data.
                val padded = SequenceInputStream(raw, ByteArrayInputStream(ByteArray(1)))
                object : InflaterInputStream(padded, inflater, 8 * 1024) {
                    override fun close() {
                        super.close()
                        inflater.end()
                    }
                }
            }
            else -> throw ZipException("unsupported compression: ${item.name}")
        }
    }

    override fun close() = source.close()

    private fun ByteBuffer.u16(at: Int): Int = getShort(at).toInt() and 0xFFFF
    private fun ByteBuffer.u32(at: Int): Long = getInt(at).toLong() and MAX_U32

    private companion object {
        const val END = 0x06054b50
        const val CENTRAL = 0x02014b50
        const val LOCAL = 0x04034b50
        const val ZIP64_END = 0x06064b50
        const val ZIP64_LOCATOR = 0x07064b50
        const val MAX_U32 = 0xFFFFFFFFL
        const val MAX_DIRECTORY_BYTES = 32L * 1024 * 1024
    }
}
