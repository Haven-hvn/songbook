package app.ipfsmedia.core.player

import haven.mobile.core.cache.PieceByteSource
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.RandomAccessFile

/** Real-artifact check: video 174's actual piece from Filecoin (not synthetic). */
class RealPiece174Test {

    private class FilePiece(file: File) : PieceByteSource {
        private val raf = RandomAccessFile(file, "r")
        var readCalls = 0
        var bytesRead = 0L
        override val totalBytes: Long = file.length()
        override fun readAt(offset: Long, length: Int): ByteArray {
            readCalls++
            bytesRead += length
            val out = ByteArray(length)
            synchronized(raf) { raf.seek(offset); raf.readFully(out) }
            return out
        }
        override fun awaitTotalBytes(): Long = totalBytes
        override fun close() { raf.close() }
    }

    @Test
    fun `real piece 174 indexes fast and serves head mid tail exactly`() {
        val file = File("/root/pieces/piece174.raw")
        assumeTrue(file.isFile, "real piece not downloaded")

        // 1) Fast index must succeed on the real CAR (480 x 1MiB leaves + trailing root).
        val probe = FilePiece(file)
        val extents = CarFastIndex.tryIndex({ o, l -> probe.readAt(o, l) }, file.length())
        assertNotNull(extents, "fast index declined the real 174 CAR")
        println("fastIndex reads=${probe.readCalls} bytes=${probe.bytesRead} extents=${extents!!.size}")
        assertTrue(probe.bytesRead < 8L * 1024 * 1024, "fast index read ${probe.bytesRead} bytes")

        // 2) Reference bytes from the independent local-file indexer.
        val reference = CarFeeRangeSource(file)
        val blobSize = reference.logicalSize
        println("blobSize=$blobSize")
        assertEquals(blobSize, extents.sumOf { it.length })

        // 3) Progressive (streaming) source: head, mid, and the moov-bearing tail
        //    must match the reference while touching only a small part of the piece.
        val piece = FilePiece(file)
        val source = ProgressiveCarFeeRangeSource(piece)
        fun check(offset: Long, len: Int) {
            assertArrayEquals(reference.readAt(offset, len), source.readAt(offset, len), "at $offset")
        }
        check(0L, 4096)                                   // FEE envelope + ftyp region
        check(blobSize / 2, 4096)                         // mid mdat
        check(blobSize - 1_300_000L, 4096)                // start of tail region
        check(blobSize - 4096L, 4096)                     // very end (inside moov in plaintext terms)
        println("progressive reads=${piece.readCalls} bytes=${piece.bytesRead} of ${file.length()}")
        assertTrue(
            piece.bytesRead < 32L * 1024 * 1024,
            "streaming head+tail reads touched ${piece.bytesRead} bytes of ${file.length()}",
        )
        source.close()
        reference.close()
    }
}
