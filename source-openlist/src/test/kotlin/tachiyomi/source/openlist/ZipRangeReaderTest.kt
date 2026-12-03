package tachiyomi.source.openlist

import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The archive reader takes its offsets from the central directory and then reads data at those offsets, so a
 * mistake there reads the wrong bytes or nothing at all. These run the same arithmetic against an in-memory zip.
 */
class ZipRangeReaderTest {

    /** Serves an in-memory file, so the reader's range arithmetic is what is being tested. */
    private class BytesSource(private val bytes: ByteArray) : OpenListRangeReader {
        override val size: Long get() = bytes.size.toLong()

        var requests = 0
            private set

        override suspend fun read(offset: Long, length: Long): ByteArray {
            requests++
            val end = if (length < 0) bytes.size.toLong() else minOf(bytes.size.toLong(), offset + length)
            return bytes.copyOfRange(offset.toInt(), end.toInt())
        }
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    @Test
    fun `reads every entry with the right offsets`() = runOffMain {
        val pages = mapOf(
            "001.jpg" to ByteArray(4096) { it.toByte() },
            "002.jpg" to ByteArray(1024) { (it * 7).toByte() },
            "010.jpg" to ByteArray(200) { 0x42 },
        )
        val source = BytesSource(zipOf(pages))
        val reader = ZipRangeReader(source)

        val entries = reader.entries()
        assertEquals(pages.keys.toList() as List<String>, entries.map { it.name })

        entries.forEach { entry ->
            val read = reader.readEntry(entry, entry.dataOffset).use { it.readBytes() }
            assertEquals(
                pages.getValue(entry.name).toList(),
                read.toList(),
                "content of ${entry.name}",
            )
        }
    }

    @Test
    fun `reads a stored entry as its raw bytes`() = runOffMain {
        // Stored entries are copied rather than inflated, which is a separate branch of readEntry
        val content = ByteArray(512) { (it % 251).toByte() }
        val source = BytesSource(zipOf(mapOf("stored.jpg" to content)))
        val reader = ZipRangeReader(source)

        val entry = reader.entries().single()
        val read = reader.readEntry(entry, entry.dataOffset).use { it.readBytes() }
        assertEquals(content.toList(), read.toList())
    }

    @Test
    fun `reports a truncated file instead of guessing`() = runOffMain {
        val truncated = zipOf(mapOf("a.jpg" to ByteArray(100))).copyOf(20)
        val reader = ZipRangeReader(BytesSource(truncated))

        val failed = runCatching { reader.entries() }.isFailure
        assertTrue(failed, "a file without an end of central directory must fail")
    }

    private fun runOffMain(block: suspend () -> Unit) {
        kotlinx.coroutines.runBlocking { block() }
    }
}