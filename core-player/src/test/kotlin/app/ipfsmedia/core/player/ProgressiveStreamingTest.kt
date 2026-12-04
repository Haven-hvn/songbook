package app.ipfsmedia.core.player

import androidx.media3.common.C
import dev.ic.kotlin.cbor.CborEncoder
import dev.ic.kotlin.cbor.CborValue
import dev.ic.kotlin.crypto.fee.Fee
import haven.mobile.core.cache.ProgressivePieceFile
import haven.mobile.core.cache.RangeTransport
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * True-streaming proof: a FEE blob served range-by-range decrypts and reads at the head
 * (and at a seek target) while most of the piece has not been downloaded yet.
 */
class ProgressiveStreamingTest {

    @TempDir
    lateinit var tempDir: File

    private val kek = ByteArray(32) { (it + 1).toByte() }
    private val cek = ByteArray(32) { (it + 0x40).toByte() }
    private val plaintext = ByteArray(40_000) { ((it * 7) % 251).toByte() }

    private class FakeTransport(private val data: ByteArray) : RangeTransport {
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
                val take = minOf(613L, end - at).toInt()
                sink(data.copyOfRange(at.toInt(), at.toInt() + take), at)
                at += take
            }
            return data.size.toLong()
        }
    }

    @Test
    fun `fee playback decrypts the head before the piece finishes downloading`() {
        val car = writeCar(buildBlob(), splitAt = 5_000, withDagPb = true)
        val transport = FakeTransport(car)
        val piece = ProgressivePieceFile(File(tempDir, "stream.part"), transport, chunkBytes = 1_024)
        val source = ProgressiveCarFeeRangeSource(piece)
        val ds = FeeDataSource(source, kek.copyOf(), keyIsKek = true, plaintextLength = plaintext.size.toLong())

        assertEquals(plaintext.size.toLong(), ds.begin(0, C.LENGTH_UNSET.toLong()))
        val head = ByteArray(3_000)
        var done = 0
        while (done < head.size) {
            val n = ds.read(head, done, head.size - done)
            assertTrue(n > 0)
            done += n
        }
        assertArrayEquals(plaintext.copyOfRange(0, 3_000), head)
        assertFalse(piece.isComplete, "playback started before the whole piece downloaded")
        assertTrue(
            piece.downloadedBytes < car.size,
            "only part of the piece should be down (${piece.downloadedBytes} of ${car.size})",
        )
        ds.close()
    }

    @Test
    fun `a seek range-fetches its target instead of downloading everything before it`() {
        val car = writeCar(buildBlob(), splitAt = 5_000, withDagPb = false)
        val transport = FakeTransport(car)
        val piece = ProgressivePieceFile(File(tempDir, "seek.part"), transport, chunkBytes = 1_024)
        val source = ProgressiveCarFeeRangeSource(piece)
        val ds = FeeDataSource(source, kek.copyOf(), keyIsKek = true, plaintextLength = plaintext.size.toLong())

        assertEquals(2_000L, ds.begin(30_000, 2_000))
        val out = ByteArray(2_000)
        var done = 0
        while (done < out.size) {
            val n = ds.read(out, done, out.size - done)
            assertTrue(n > 0)
            done += n
        }
        assertArrayEquals(plaintext.copyOfRange(30_000, 32_000), out)
        assertFalse(piece.isComplete)
        ds.close()
    }

    @Test
    fun `clear media streams as plain ranges while downloading`() {
        val media = ByteArray(30_000) { ((it * 13) % 241).toByte() }
        val transport = FakeTransport(media)
        val piece = ProgressivePieceFile(File(tempDir, "clear.part"), transport, chunkBytes = 1_024)
        val source = ProgressiveCarFeeRangeSource(piece)
        // Non-CAR payload: the source is the media itself.
        val bytes = source.readAt(10_000, 4_000)
        assertArrayEquals(media.copyOfRange(10_000, 14_000), bytes)
        assertEquals(media.size, source.size())
        assertFalse(piece.isComplete)
        source.close()
    }

    // ---- CAR wrapper (mirrors FeeDataSourceTest) ----

    private fun writeCar(blob: ByteArray, splitAt: Int, withDagPb: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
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
        fun frame(codec: Long, payload: ByteArray) {
            val cid = cid(codec, payload)
            out.write(varint((cid.size + payload.size).toLong()))
            out.write(cid)
            out.write(payload)
        }
        frame(RAW_CODEC, blob.copyOfRange(0, splitAt))
        if (withDagPb) frame(DAG_PB_CODEC, byteArrayOf(0x0A, 0x02, 0x08, 0x01))
        frame(RAW_CODEC, blob.copyOfRange(splitAt, blob.size))
        return out.toByteArray()
    }

    private fun cid(codec: Long, payload: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        val out = ByteArrayOutputStream()
        out.write(varint(1))
        out.write(varint(codec))
        out.write(varint(0x12))
        out.write(varint(digest.size.toLong()))
        out.write(digest)
        return out.toByteArray()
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
