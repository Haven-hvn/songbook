package haven.mobile.core.cache

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StreamedPieceFileTest {

    @TempDir
    lateinit var tempDir: File

    private val data = ByteArray(50_000) { ((it * 31) % 253).toByte() }

    private fun piece(name: String = "streamed-${System.nanoTime()}.part") =
        StreamedPieceFile(File(tempDir, name))

    @Test
    fun `head is readable before the stream completes`() {
        val piece = piece()
        piece.append(data.copyOfRange(0, 10_000))
        assertArrayEquals(data.copyOfRange(0, 5_000), piece.readAt(0, 5_000))
        assertEquals(10_000L, piece.downloadedBytes)
        assertEquals(null, piece.totalBytes)
        piece.close()
    }

    @Test
    fun `a read past the frontier waits for appends then returns`() {
        val piece = piece()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<ByteArray> { piece.readAt(40_000, 5_000) }
            Thread.sleep(150) // let the reader block on the frontier
            assertTrue(!future.isDone, "reader must wait for bytes that have not landed")
            piece.append(data.copyOfRange(0, 45_000))
            assertArrayEquals(data.copyOfRange(40_000, 45_000), future.get(10, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
            piece.close()
        }
    }

    @Test
    fun `completion publishes the total and clamps reads at EOF`() {
        val piece = piece()
        piece.append(data)
        piece.complete()
        assertEquals(data.size.toLong(), piece.awaitTotalBytes())
        assertEquals(data.size.toLong(), piece.totalBytes)
        val tail = piece.readAt(data.size - 10L, 4_096)
        assertEquals(10, tail.size)
        assertArrayEquals(data.copyOfRange(data.size - 10, data.size), tail)
        piece.close()
    }

    @Test
    fun `a failed stream throws for unsatisfiable reads but serves landed bytes`() {
        val piece = piece()
        piece.append(data.copyOfRange(0, 1_000))
        piece.fail(IOException("fanout exhausted"))
        assertArrayEquals(data.copyOfRange(0, 500), piece.readAt(0, 500))
        assertThrows(IOException::class.java) { piece.readAt(40_000, 100) }
        assertThrows(IOException::class.java) { piece.awaitTotalBytes() }
        piece.close()
    }
}
