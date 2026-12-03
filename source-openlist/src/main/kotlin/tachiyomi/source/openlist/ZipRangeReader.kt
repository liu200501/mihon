package tachiyomi.source.openlist

import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.InflaterInputStream

/** One image inside a chapter archive. */
data class ZipEntry(
    val name: String,
    /** Offset of the entry's data, i.e. after its local header. */
    val dataOffset: Long,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val method: Int,
) {
    val isStored: Boolean get() = method == ZipRangeReader.METHOD_STORED
    val isDeflated: Boolean get() = method == ZipRangeReader.METHOD_DEFLATE
}

/**
 * Reads a chapter archive over HTTP ranges, keeping only the central directory in memory.
 *
 * Archives are read through `Range` because that is the only way to avoid pulling a whole chapter, which is
 * gigabytes on a cloud mount that has to fetch it from the provider first.
 */
class ZipRangeReader(
    private val source: OpenListRangeReader,
    private val charset: Charset = defaultEntryCharset,
) {

    /** Parsed central directory, fetched once per chapter. */
    suspend fun entries(): List<ZipEntry> {
        val fileSize = source.size
        if (fileSize <= 0) throw IllegalStateException("OpenList reported no size for the archive")

        // The directory always sits at the end, so one read of the tail is enough for EOCD plus the directory
        val tailLength = minOf(fileSize, TAIL_LIMIT)
        val tailStart = fileSize - tailLength
        val tail = source.read(tailStart, tailLength)

        val eocdOffset = findEndOfCentralDirectory(tail)
        if (eocdOffset < 0) throw IllegalStateException("Not a zip archive, or it was truncated")

        val buffer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        val entryCount = buffer.getU16(eocdOffset + 10)
        val directorySize = buffer.getU32(eocdOffset + 12)
        val directoryOffset = buffer.getU32(eocdOffset + 16)

        // Every entry also stores its local header length, which is needed to find the data
        val directory = if (directoryOffset >= tailStart && directoryOffset + directorySize <= fileSize) {
            tail.copyOfRange(
                (directoryOffset - tailStart).toInt(),
                (directoryOffset - tailStart + directorySize).toInt(),
            )
        } else {
            // A directory too large for one tail read: fetch it exactly
            source.read(directoryOffset, directorySize)
        }

        return parseCentralDirectory(directory, entryCount)
    }

    /**
     * Reads one entry, decompressing it when needed. The local header is read first because its length varies
     * with the stored name and extra field, and the central directory only points at that header.
     */
    suspend fun readEntry(entry: ZipEntry, headerOffset: Long): InputStream {
        val header = source.read(headerOffset, LOCAL_HEADER_MAX)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        if (buffer.getU32(0) != LOCAL_HEADER_SIGNATURE) {
            throw IllegalStateException("Bad local header for ${entry.name}")
        }
        val nameLength = buffer.getU16(26)
        val extraLength = buffer.getU16(28)
        val dataStart = headerOffset + 30 + nameLength + extraLength

        return when {
            entry.isStored -> RangeInputStream(source, dataStart, entry.compressedSize)
            entry.isDeflated -> InflaterInputStream(
                RangeInputStream(source, dataStart, entry.compressedSize),
                ZipInflater(),
            )
            else -> throw IllegalStateException(
                "Unsupported compression method ${entry.method} for ${entry.name}",
            )
        }
    }

    private fun parseCentralDirectory(directory: ByteArray, expectedCount: Int): List<ZipEntry> {
        val buffer = ByteBuffer.wrap(directory).order(ByteOrder.LITTLE_ENDIAN)
        val entries = ArrayList<ZipEntry>(expectedCount)
        var offset = 0
        while (offset + CENTRAL_HEADER_SIZE <= directory.size) {
            if (buffer.getU32(offset) != CENTRAL_HEADER_SIGNATURE) break

            val method = buffer.getU16(offset + 10)
            val compressedSize = buffer.getU32(offset + 20)
            val uncompressedSize = buffer.getU32(offset + 24)
            val nameLength = buffer.getU16(offset + 28)
            val extraLength = buffer.getU16(offset + 30)
            val commentLength = buffer.getU16(offset + 32)
            val flags = buffer.getU16(offset + 8)
            val localHeaderOffset = buffer.getU32(offset + 42)

            val nameStart = offset + CENTRAL_HEADER_SIZE
            if (nameStart + nameLength > directory.size) break
            val name = decodeName(directory, nameStart, nameLength, flags)

            if (!name.endsWith('/')) {
                entries += ZipEntry(
                    name = name,
                    dataOffset = localHeaderOffset,
                    compressedSize = compressedSize,
                    uncompressedSize = uncompressedSize,
                    method = method,
                )
            }

            offset = nameStart + nameLength + extraLength + commentLength
        }
        return entries
    }

    /**
     * Archives from Windows tools often store GBK names without setting the UTF-8 flag, and decoding those as
     * UTF-8 produces replacement characters that no longer match the archive. Falling back keeps the real names.
     */
    private fun decodeName(directory: ByteArray, start: Int, length: Int, flags: Int): String {
        val isUtf8 = flags and UTF8_FLAG != 0
        if (isUtf8) return String(directory, start, length, Charsets.UTF_8)

        val decoded = String(directory, start, length, Charsets.UTF_8)
        return if (decoded.contains('\uFFFD')) {
            String(directory, start, length, charset)
        } else {
            decoded
        }
    }

    private fun findEndOfCentralDirectory(bytes: ByteArray): Int {
        var offset = bytes.size - END_OF_CENTRAL_DIRECTORY_SIZE
        while (offset >= 0) {
            if (bytes[offset] == 0x50.toByte() && bytes[offset + 1] == 0x4b.toByte() &&
                bytes[offset + 2] == 0x05.toByte() && bytes[offset + 3] == 0x06.toByte()
            ) {
                return offset
            }
            offset--
        }
        return -1
    }

    companion object {
        const val METHOD_STORED = 0
        const val METHOD_DEFLATE = 8

        private const val TAIL_LIMIT = 128 * 1024L
        const val LOCAL_HEADER_MAX = 1024L
        private const val CENTRAL_HEADER_SIZE = 46
        private const val END_OF_CENTRAL_DIRECTORY_SIZE = 22
        private const val LOCAL_HEADER_SIGNATURE = 0x04034b50L
        private const val CENTRAL_HEADER_SIGNATURE = 0x02014b50L
        private const val UTF8_FLAG = 0x0800

        val defaultEntryCharset: Charset = runCatching { Charset.forName("GBK") }
            .getOrElse { Charsets.ISO_8859_1 }

        internal fun ByteBuffer.getU16(index: Int): Int = getShort(index).toInt() and 0xFFFF

        internal fun ByteBuffer.getU32(index: Int): Long = getInt(index).toLong() and 0xFFFFFFFFL
    }
}

/** Reusable raw deflate without a zlib wrapper, which is what zip entries hold. */
private class ZipInflater : java.util.zip.Inflater(true)

/**
 * Bytes of a remote file exposed as a stream. It reads ahead in blocks so a decompressor's many small reads do
 * not become many HTTP requests.
 */
private class RangeInputStream(
    private val source: OpenListRangeReader,
    private val start: Long,
    private val length: Long,
) : InputStream() {

    private var position = start
    private val end = start + length
    private var buffer = ByteArray(0)
    private var bufferOffset = 0

    override fun read(): Int {
        if (!ensureBuffered()) return -1
        return buffer[bufferOffset++].toInt() and 0xFF
    }

    override fun read(destination: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (!ensureBuffered()) return -1
        val available = buffer.size - bufferOffset
        val toCopy = minOf(count, available)
        System.arraycopy(buffer, bufferOffset, destination, offset, toCopy)
        bufferOffset += toCopy
        return toCopy
    }

    override fun available(): Int = buffer.size - bufferOffset

    override fun close() {
        buffer = ByteArray(0)
        bufferOffset = 0
    }

    private fun ensureBuffered(): Boolean {
        if (bufferOffset < buffer.size) return true
        if (position >= end) return false

        val block = minOf(end - position, BLOCK_SIZE)
        // The reader consumes streams on its own IO thread, and the client is suspending; the fetch is bridged here
        // so decompression can stay synchronous
        buffer = runBlocking { source.read(position, block) }
        bufferOffset = 0
        position += buffer.size
        return buffer.isNotEmpty()
    }

    companion object {
        private const val BLOCK_SIZE = 512 * 1024L
    }
}
