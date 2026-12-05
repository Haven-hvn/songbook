package app.ipfsmedia.core.player

import androidx.media3.common.C
import dev.ic.kotlin.cbor.CborEncoder
import dev.ic.kotlin.cbor.CborValue
import dev.ic.kotlin.crypto.fee.Fee
import haven.mobile.core.cache.StreamedPieceFile
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Playback over the fanout-streamed piece: foc delivers the CAR in order into a
 * [StreamedPieceFile], and the FEE source decrypts from the landed prefix while the
 * stream is still running.
 */
class FanoutStreamingTest {

    @TempDir
    lateinit var tempDir: File

    private val kek = ByteArray(32) { (it + 1).toByte() }
    private val cek = ByteArray(32) { (it + 0x40).toByte() }
    private val plaintext = ByteArray(600_000) { ((it * 7) % 251).toByte() }

    @Test
    fun `fee playback decrypts the head while the fanout stream is still running`() {
        val blob = buildBlob()
        val car = writeCar(blob, splitAt = 262_144)
        val piece = StreamedPieceFile(File(tempDir, "fanout.part"))
        val source = ProgressiveCarFeeRangeSource(piece)

        // Only the head of the CAR has landed: the blob head is already readable.
        piece.append(car.copyOfRange(0, 300_000))
        assertFalse(piece.isComplete)
        assertArrayEquals(blob.copyOfRange(0, 1_000), source.readAt(0, 1_000))

        // The rest of the fanout stream arrives in the background.
        val feeder = Executors.newSingleThreadExecutor()
        feeder.submit {
            var pos = 300_000
            while (pos < car.size) {
                val end = minOf(pos + 50_000, car.size)
                piece.append(car.copyOfRange(pos, end))
                pos = end
            }
            piece.complete()
        }

        val ds = FeeDataSource(source, kek.copyOf(), keyIsKek = true, plaintextLength = plaintext.size.toLong())
        assertEquals(plaintext.size.toLong(), ds.begin(0, C.LENGTH_UNSET.toLong()))
        val head = ByteArray(3_000)
        var done = 0
        while (done < head.size) {
            val n = ds.read(head, done, head.size - done)
            assertTrue(n > 0) { "read returned $n" }
            done += n
        }
        assertArrayEquals(plaintext.copyOfRange(0, 3_000), head)
        ds.close()
        feeder.shutdown()
        assertTrue(feeder.awaitTermination(10, TimeUnit.SECONDS))
    }

    private fun assertTrue(value: Boolean, message: () -> String = { "expected true" }) =
        org.junit.jupiter.api.Assertions.assertTrue(value, message)

    // ---- CAR + FEE blob builders (mirrors ProgressiveStreamingTest) ----

    private fun writeCar(blob: ByteArray, splitAt: Int): ByteArray {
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
        var pos = 0
        while (pos < blob.size) {
            val end = minOf(pos + splitAt, blob.size)
            frame(RAW_CODEC, blob.copyOfRange(pos, end))
            pos = end
        }
        return out.toByteArray()
    }

    private fun cid(codec: Long, payload: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        val out = ByteArrayOutputStream()
        out.write(varint(1)); out.write(varint(codec)); out.write(varint(0x12))
        out.write(varint(digest.size.toLong())); out.write(digest)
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

    private fun buildBlob(chunkSize: Int = 8192): ByteArray {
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
                CborValue.CborMap(linkedMapOf(CborValue.CborUnsigned(1L) to CborValue.CborNegative(Fee.ALG_A256KW))),
                CborValue.CborByteString(aesKeyWrap(kek, cek)),
            ),
        )
        val envelopeBytes = CborEncoder.encode(
            CborValue.CborTag(96L, CborValue.CborArray(
                listOf(CborValue.CborByteString(protectedBytes), CborValue.CborMap(emptyMap()),
                    CborValue.CborNull, CborValue.CborArray(listOf(recipient))))),
        )
        val aad = CborEncoder.encode(
            CborValue.CborArray(listOf(CborValue.CborTextString("Encrypt"),
                CborValue.CborByteString(protectedBytes), CborValue.CborByteString(ByteArray(0)))),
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
    }
}
