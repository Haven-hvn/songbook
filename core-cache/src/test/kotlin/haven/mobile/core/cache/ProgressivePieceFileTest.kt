package haven.mobile.core.cache

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class ProgressivePieceFileTest {

    @TempDir
    lateinit var tempDir: File

    private val data = ByteArray(20_000) { ((it * 31) % 253).toByte() }

    /** Serves exact ranges from memory, in small sink deliveries, and records every request. */
    private class FakeTransport(
        private val data: ByteArray,
        private val sinkChunk: Int = 977,
    ) : RangeTransport {
        val requests = mutableListOf<LongRange>()

        override fun downloadRange(
            offset: Long,
            length: Long,
            sink: (bytes: ByteArray, atOffset: Long) -> Unit,
        ): Long {
            requests += LongRange(offset, offset + length - 1)
            var at = offset
            val end = minOf(offset + length, data.size.toLong())
            while (at < end) {
                val take = minOf(sinkChunk.toLong(), end - at).toInt()
                sink(data.copyOfRange(at.toInt(), at.toInt() + take), at)
                at += take
            }
            return data.size.toLong()
        }
    }

    private fun piece(transport: RangeTransport, chunkBytes: Int = 1_024): ProgressivePieceFile =
        ProgressivePieceFile(File(tempDir, "piece-${System.nanoTime()}.part"), transport, chunkBytes)

    @Test
    fun `a middle range is readable before the whole piece has downloaded`() {
        val transport = FakeTransport(data)
        val piece = piece(transport)
        val slice = piece.readAt(8_000, 2_000)
        assertArrayEquals(data.copyOfRange(8_000, 10_000), slice)
        assertEquals(data.size.toLong(), piece.totalBytes)
        assertFalse(piece.isComplete, "playback must not wait for the full download")
        assertTrue(piece.downloadedBytes < data.size, "only the needed range should be down, got ${piece.downloadedBytes}")
        assertTrue(transport.requests.any { it.first == 8_000L }, "the read must range-fetch its own offset, got ${transport.requests}")
        piece.close()
    }

    @Test
    fun `the head is readable immediately and learns the total size`() {
        val transport = FakeTransport(data)
        val piece = piece(transport)
        assertArrayEquals(data.copyOfRange(0, 100), piece.readAt(0, 100))
        assertEquals(data.size.toLong(), piece.awaitTotalBytes())
        assertFalse(piece.isComplete)
        piece.close()
    }

    @Test
    fun `prefetch walks the piece to completion`() = runBlocking {
        val transport = FakeTransport(data)
        val piece = piece(transport, chunkBytes = 1_024)
        val job: Job = piece.startPrefetch(CoroutineScope(Dispatchers.IO))
        job.join()
        assertTrue(piece.isComplete)
        assertArrayEquals(data, piece.readAt(0, data.size))
        assertEquals(data.size.toLong(), piece.downloadedBytes)
        piece.close()
    }

    @Test
    fun `reads past the end clamp to the total instead of refetching forever`() {
        val transport = FakeTransport(data)
        val piece = piece(transport)
        val tail = piece.readAt(data.size - 10L, 4_096)
        assertEquals(10, tail.size)
        assertArrayEquals(data.copyOfRange(data.size - 10, data.size), tail)
        piece.close()
    }

    @Test
    fun `endpoint urls mirror foc-cache url building`() {
        val ref = cloud.filecoin.foc.cache.PieceRef(
            pieceCid = "bafk-test",
            size = 0,
            providerServiceUrls = listOf("https://sp.example/"),
        )
        assertEquals(listOf("https://sp.example/piece/bafk-test"), ProgressiveEndpoints.urlsFor(ref))
        val noEndpoint = cloud.filecoin.foc.cache.PieceRef(
            pieceCid = "bafk-test",
            size = 0,
            providerServiceUrls = emptyList(),
        )
        assertTrue(ProgressiveEndpoints.urlsFor(noEndpoint).isEmpty())
    }

    @Test
    fun `a failing endpoint surfaces IOException and a later read can retry`() {
        var attempts = 0
        val flaky = object : RangeTransport {
            override fun downloadRange(
                offset: Long,
                length: Long,
                sink: (bytes: ByteArray, atOffset: Long) -> Unit,
            ): Long {
                attempts++
                if (attempts == 1) throw IOException("boom")
                sink(data.copyOfRange(offset.toInt(), (offset + length).toInt()), offset)
                return data.size.toLong()
            }
        }
        val piece = piece(flaky)
        org.junit.jupiter.api.Assertions.assertThrows(IOException::class.java) { piece.readAt(0, 10) }
        assertArrayEquals(data.copyOfRange(0, 10), piece.readAt(0, 10))
        piece.close()
    }
}
