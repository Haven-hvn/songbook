package app.ipfsmedia.core.player

import androidx.media3.common.C
import dev.ic.kotlin.cbor.CborEncoder
import dev.ic.kotlin.cbor.CborValue
import dev.ic.kotlin.crypto.fee.Fee
import haven.mobile.core.cache.PieceByteSource
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Seekable progressive playback: O(1) CAR indexing from head+tail, and a
 * [StreamingSession] that survives ExoPlayer's seek close/open cycle.
 */
class SeekableStreamingTest {

    @TempDir
    lateinit var tempDir: File

    private val kek = ByteArray(32) { (it + 1).toByte() }
    private val cek = ByteArray(32) { (it + 0x40).toByte() }
    private val plaintext = ByteArray(40_000) { ((it * 7) % 251).toByte() }

    private class InMemoryPiece(private val data: ByteArray) : PieceByteSource {
        val readOffsets = mutableListOf<Long>()
        var closed = false
            private set

        override val totalBytes: Long get() = data.size.toLong()

        override fun readAt(offset: Long, length: Int): ByteArray {
            readOffsets += offset
            if (offset < 0 || offset + length > data.size) {
                throw IOException("read [$offset, ${offset + length}) of ${data.size}")
            }
            return data.copyOfRange(offset.toInt(), (offset + length).toInt())
        }

        override fun awaitTotalBytes(): Long = data.size.toLong()

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `fast CAR index derives all extents from head and tail reads only`() {
        val blob = buildBlob()
        // Many leaves so a sequential frame scan would need many header reads.
        val car = writeCarWithTrailingRoot(blob, leafSize = 997)
        val piece = InMemoryPiece(car)

        val extents = CarFastIndex.tryIndex({ o, l -> piece.readAt(o, l) }, car.size.toLong())

        requireNotNull(extents) { "fast index should succeed for a flat UnixFS CAR" }
        val indexed = extents.sumOf { it.length }
        assertEquals(blob.size.toLong(), indexed)
        assertTrue(
            piece.readOffsets.size <= 4,
            "fast index should be O(1) reads, was ${piece.readOffsets.size}: ${piece.readOffsets}",
        )
        // Extents map back to the exact blob bytes.
        val source = ProgressiveCarFeeRangeSource(InMemoryPiece(car))
        assertArrayEquals(blob.copyOfRange(0, 500), source.readAt(0L, 500))
        assertArrayEquals(
            blob.copyOfRange(blob.size - 500, blob.size),
            source.readAt((blob.size - 500).toLong(), 500),
        )
        source.close()
    }

    @Test
    fun `fast CAR index expands a multi-level UnixFS tree`() {
        val blob = buildBlob()
        // Importers cap links per node, so large files get intermediate
        // dag-pb nodes between the leaves and the root (Helia width 1024,
        // grouped by 3 here to force the shape at test size).
        val car = writeCarWithIntermediateRoot(blob, leafSize = 997, group = 3)
        val piece = InMemoryPiece(car)

        val extents = CarFastIndex.tryIndex({ o, l -> piece.readAt(o, l) }, car.size.toLong())

        requireNotNull(extents) { "fast index should expand intermediate dag-pb nodes" }
        assertEquals(blob.size.toLong(), extents.sumOf { it.length })
        val source = ProgressiveCarFeeRangeSource(InMemoryPiece(car))
        assertArrayEquals(
            blob.copyOfRange(blob.size - 500, blob.size),
            source.readAt((blob.size - 500).toLong(), 500),
        )
        source.close()
    }

    @Test
    fun `fast CAR index handles a leading UnixFS root`() {
        val blob = buildBlob()
        val car = writeCarRootFirst(blob, leafSize = 997)
        val extents = CarFastIndex.tryIndex(
            { o, l -> InMemoryPiece(car).readAt(o, l) },
            car.size.toLong(),
        )
        requireNotNull(extents) { "fast index should handle a root-first CAR" }
        assertEquals(blob.size.toLong(), extents.sumOf { it.length })
        val source = ProgressiveCarFeeRangeSource(InMemoryPiece(car))
        assertArrayEquals(
            blob.copyOfRange(blob.size - 500, blob.size),
            source.readAt((blob.size - 500).toLong(), 500),
        )
        source.close()
    }

    @Test
    fun `fast index falls back for a CAR whose root is not trailing`() {
        val blob = buildBlob()
        // Dag-pb sits between leaves (the old test shape): no trailing root to derive from.
        val car = writeCarMidRoot(blob, splitAt = 5_000)
        val extents = CarFastIndex.tryIndex(
            { o, l -> InMemoryPiece(car).readAt(o, l) },
            car.size.toLong(),
        )
        // Either it declines (sequential fallback serves reads) or it is still exact.
        if (extents == null) {
            val source = ProgressiveCarFeeRangeSource(InMemoryPiece(car))
            assertArrayEquals(blob.copyOfRange(3_000, 4_000), source.readAt(3_000L, 1_000))
            source.close()
        } else {
            assertEquals(blob.size.toLong(), extents.sumOf { it.length })
        }
    }

    @Test
    fun `session survives DataSource close and reopen at a seek offset`() {
        val blob = buildBlob()
        val car = writeCarMidRoot(blob, splitAt = 5_000)
        val piece = InMemoryPiece(car)
        val source = ProgressiveCarFeeRangeSource(piece)
        val envelope = Fee.readEnvelope(source)
        val session = StreamingSession(
            recordKey = "rec",
            pieceCid = "piece",
            source = source,
            envelope = envelope,
            cek = envelope.unwrapCek(kek),
            lengthBytes = plaintext.size.toLong(),
        )

        fun openAt(position: Long): FeeDataSource {
            session.acquire()
            return FeeDataSource(
                source = session.source,
                key = ByteArray(0),
                keyIsKek = false,
                plaintextLength = session.lengthBytes,
                preloadedEnvelope = session.envelope,
                preloadedCek = session.cek,
                ownsSource = false,
            ).also { it.begin(position, C.LENGTH_UNSET.toLong()) }
        }

        // open(0) -> read head -> close() (extractor seek), as ExoPlayer does.
        val first = openAt(0)
        val head = ByteArray(2_000)
        var done = 0
        while (done < head.size) {
            val n = first.read(head, done, head.size - done)
            assertTrue(n > 0)
            done += n
        }
        assertArrayEquals(plaintext.copyOfRange(0, 2_000), head)
        first.close()
        session.release()
        assertFalse(piece.closed, "DataSource close must not close the session's piece")
        assertEquals(0, session.borrowerCount)

        // open(tail) -> read the seek target from the same session.
        val second = openAt(30_000)
        val tail = ByteArray(2_000)
        done = 0
        while (done < tail.size) {
            val n = second.read(tail, done, tail.size - done)
            assertTrue(n > 0)
            done += n
        }
        assertArrayEquals(plaintext.copyOfRange(30_000, 32_000), tail)
        second.close()
        session.release()

        session.close()
        assertTrue(piece.closed, "only the session owner closes the piece")
    }

    // ---- CAR builders ----

    /** Leaves in order, then one flat dag-pb root linking every leaf with its size. */
    private fun writeCarWithTrailingRoot(blob: ByteArray, leafSize: Int): ByteArray {
        val leaves = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < blob.size) {
            val end = minOf(pos + leafSize, blob.size)
            leaves += blob.copyOfRange(pos, end)
            pos = end
        }
        val root = ByteArrayOutputStream()
        // PBNode field 1 (Data): a UnixFS marker; content is ignored by the indexer.
        writeProtoBytes(root, 1, byteArrayOf(0x08, 0x02))
        for (leaf in leaves) {
            val link = ByteArrayOutputStream()
            writeProtoBytes(link, 1, cid(RAW_CODEC, leaf))
            writeProtoVarintField(link, 3, leaf.size.toLong())
            writeProtoBytes(root, 2, link.toByteArray())
        }
        val out = ByteArrayOutputStream()
        writeCarHeader(out)
        for (leaf in leaves) writeFrame(out, RAW_CODEC, leaf)
        writeFrame(out, DAG_PB_CODEC, root.toByteArray())
        return out.toByteArray()
    }

    private fun dagPbNode(links: List<Pair<ByteArray, Long>>): ByteArray {
        val node = ByteArrayOutputStream()
        writeProtoBytes(node, 1, byteArrayOf(0x08, 0x02))
        for ((hash, tsize) in links) {
            val link = ByteArrayOutputStream()
            writeProtoBytes(link, 1, hash)
            writeProtoVarintField(link, 3, tsize)
            writeProtoBytes(node, 2, link.toByteArray())
        }
        return node.toByteArray()
    }

    /** Leaves, then intermediate dag-pb nodes grouping them, then the root. */
    private fun writeCarWithIntermediateRoot(blob: ByteArray, leafSize: Int, group: Int): ByteArray {
        val leaves = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < blob.size) {
            val end = minOf(pos + leafSize, blob.size)
            leaves += blob.copyOfRange(pos, end)
            pos = end
        }
        val intermediates = leaves.chunked(group).map { chunk ->
            dagPbNode(chunk.map { cid(RAW_CODEC, it) to it.size.toLong() })
        }
        val root = dagPbNode(
            intermediates.mapIndexed { i, node ->
                val chunk = leaves.chunked(group)[i]
                cid(DAG_PB_CODEC, node) to chunk.sumOf { it.size }.toLong()
            },
        )
        val out = ByteArrayOutputStream()
        writeCarHeader(out)
        for (leaf in leaves) writeFrame(out, RAW_CODEC, leaf)
        for (node in intermediates) writeFrame(out, DAG_PB_CODEC, node)
        writeFrame(out, DAG_PB_CODEC, root)
        return out.toByteArray()
    }

    /** Root frame first, then every leaf (Kubo-style CAR order). */
    private fun writeCarRootFirst(blob: ByteArray, leafSize: Int): ByteArray {
        val leaves = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < blob.size) {
            val end = minOf(pos + leafSize, blob.size)
            leaves += blob.copyOfRange(pos, end)
            pos = end
        }
        val root = dagPbNode(leaves.map { multihash(it) to it.size.toLong() })
        val out = ByteArrayOutputStream()
        writeCarHeader(out)
        writeFrame(out, DAG_PB_CODEC, root)
        for (leaf in leaves) writeFrame(out, RAW_CODEC, leaf)
        return out.toByteArray()
    }

    /** Two leaves with a dag-pb frame between them (no trailing root). */
    private fun writeCarMidRoot(blob: ByteArray, splitAt: Int): ByteArray {
        val out = ByteArrayOutputStream()
        writeCarHeader(out)
        writeFrame(out, RAW_CODEC, blob.copyOfRange(0, splitAt))
        writeFrame(out, DAG_PB_CODEC, byteArrayOf(0x0A, 0x02, 0x08, 0x01))
        writeFrame(out, RAW_CODEC, blob.copyOfRange(splitAt, blob.size))
        return out.toByteArray()
    }

    private fun writeCarHeader(out: ByteArrayOutputStream) {
        val header = CborEncoder.encode(
            CborValue.CborMap(
                linkedMapOf(
                    CborValue.CborTextString("roots") to CborValue.CborArray(emptyList()),
                    CborValue.CborTextString("version") to CborValue.CborUnsigned(1L),
                ),
            ),
        )
        out.write(varint(header.size.toLong()))
        out.write(header)
    }

    private fun writeFrame(out: ByteArrayOutputStream, codec: Long, payload: ByteArray) {
        val cid = cid(codec, payload)
        out.write(varint((cid.size + payload.size).toLong()))
        out.write(cid)
        out.write(payload)
    }

    /** Bare multihash (code + length + digest), as dag-pb links carry. */
    private fun multihash(payload: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        val out = ByteArrayOutputStream()
        out.write(varint(0x12))
        out.write(varint(digest.size.toLong()))
        out.write(digest)
        return out.toByteArray()
    }

    private fun cid(codec: Long, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(varint(1))
        out.write(varint(codec))
        out.write(multihash(payload))
        return out.toByteArray()
    }

    private fun writeProtoBytes(out: ByteArrayOutputStream, field: Int, bytes: ByteArray) {
        out.write(varint(((field shl 3) or 2).toLong()))
        out.write(varint(bytes.size.toLong()))
        out.write(bytes)
    }

    private fun writeProtoVarintField(out: ByteArrayOutputStream, field: Int, value: Long) {
        out.write(varint((field shl 3).toLong()))
        out.write(varint(value))
    }

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        do {
            var b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v != 0L) b = b or 0x80
            out.write(b)
        } while (v != 0L)
        return out.toByteArray()
    }

    // ---- FEE Scheme 2 blob (mirrors FeeDataSourceTest's encoder) ----

    private fun buildBlob(chunkSize: Int = 4096): ByteArray {
        val baseNonce = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07)
        val protectedMap = CborValue.CborMap(
            linkedMapOf(
                CborValue.CborUnsigned(1L) to CborValue.CborNegative(Fee.ALG_STREAM),
                CborValue.CborUnsigned(5L) to CborValue.CborByteString(baseNonce),
                CborValue.CborUnsigned(16L) to CborValue.CborTextString(Fee.TYP_FEE),
                CborValue.CborNegative(-1L) to CborValue.CborUnsigned(chunkSize.toLong()),
                CborValue.CborNegative(-65789L) to CborValue.CborUnsigned(plaintext.size.toLong()),
            ),
        )
        val protectedBytes = CborEncoder.encode(protectedMap)
        val recipient = CborValue.CborArray(
            listOf(
                CborValue.CborByteString(ByteArray(0)),
                CborValue.CborMap(
                    linkedMapOf(CborValue.CborUnsigned(1L) to CborValue.CborNegative(Fee.ALG_A256KW)),
                ),
                CborValue.CborByteString(aesKeyWrap(kek, cek)),
            ),
        )
        val envelopeBytes = CborEncoder.encode(
            CborValue.CborTag(
                tag = 96L,
                value = CborValue.CborArray(
                    listOf(
                        CborValue.CborByteString(protectedBytes),
                        CborValue.CborMap(emptyMap()),
                        CborValue.CborNull,
                        CborValue.CborArray(listOf(recipient)),
                    ),
                ),
            ),
        )
        val aad = CborEncoder.encode(
            CborValue.CborArray(
                listOf(
                    CborValue.CborTextString("Encrypt"),
                    CborValue.CborByteString(protectedBytes),
                    CborValue.CborByteString(ByteArray(0)),
                ),
            ),
        )
        val out = ByteArrayOutputStream()
        out.write(envelopeBytes)
        val chunkCount = maxOf(1, (plaintext.size + chunkSize - 1) / chunkSize)
        for (i in 0 until chunkCount) {
            val slice = plaintext.copyOfRange(i * chunkSize, minOf((i + 1) * chunkSize, plaintext.size))
            val nonce = ByteArray(12)
            System.arraycopy(baseNonce, 0, nonce, 0, 7)
            nonce[7] = ((i ushr 24) and 0xff).toByte()
            nonce[8] = ((i ushr 16) and 0xff).toByte()
            nonce[9] = ((i ushr 8) and 0xff).toByte()
            nonce[10] = (i and 0xff).toByte()
            nonce[11] = if (i == chunkCount - 1) 0x01 else 0x00
            val gcm = Cipher.getInstance("AES/GCM/NoPadding")
            gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
            gcm.updateAAD(aad)
            out.write(gcm.doFinal(slice))
        }
        return out.toByteArray()
    }

    private fun aesKeyWrap(kek: ByteArray, plain: ByteArray): ByteArray {
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"))
        val n = plain.size / 8
        var a = ByteArray(8) { 0xA6.toByte() }
        val b = Array(n) { plain.copyOfRange(it * 8, it * 8 + 8) }
        for (j in 0..5) {
            for (i in 1..n) {
                val block = ByteArray(16)
                System.arraycopy(a, 0, block, 0, 8)
                System.arraycopy(b[i - 1], 0, block, 8, 8)
                val enc = ecb.doFinal(block)
                val msb = enc.copyOfRange(0, 8)
                b[i - 1] = enc.copyOfRange(8, 16)
                val t = (n * j + i).toLong()
                a = ByteArray(8) { k -> (msb[k].toInt() xor ((t ushr (8 * (7 - k))) and 0xff).toInt()).toByte() }
            }
        }
        val out = ByteArray(8 + plain.size)
        System.arraycopy(a, 0, out, 0, 8)
        for (i in 0 until n) System.arraycopy(b[i], 0, out, 8 + i * 8, 8)
        return out
    }

    private companion object {
        const val RAW_CODEC = 0x55L
        const val DAG_PB_CODEC = 0x70L
    }
}
