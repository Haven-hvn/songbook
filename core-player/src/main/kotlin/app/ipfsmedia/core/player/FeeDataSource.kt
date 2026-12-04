package app.ipfsmedia.core.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import dev.ic.kotlin.crypto.fee.Fee
import dev.ic.kotlin.crypto.fee.FeeRangeSource
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Random-access [FeeRangeSource] over a foc-cache piece file.
 *
 * The piece on disk is a CARv1 container; the FEE blob is the concatenation of its raw-leaf
 * (`0x55`) block payloads in arrival order — exactly what `stripCarContainer()` emits.
 * Indexing scans only frame headers and CIDs (payloads are skipped by seeking), so opening
 * costs O(frames), not O(file size). A non-CAR file is treated as the blob itself, matching
 * the passthrough in the staged path.
 */
class CarFeeRangeSource(file: File) : FeeRangeSource {
    private val raf = RandomAccessFile(file, "r")
    private val extents: List<Extent>
    val logicalSize: Long

    private data class Extent(val logicalStart: Long, val fileStart: Long, val length: Long)

    init {
        val indexed = index(raf)
        extents = indexed
        logicalSize = indexed.sumOf { it.length }
        if (logicalSize > Int.MAX_VALUE) {
            raf.close()
            throw IOException("FEE blob exceeds 2 GiB range-decryption budget ($logicalSize bytes)")
        }
    }

    override fun size(): Int = logicalSize.toInt()

    override fun readAt(offset: Int, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset.toLong() + length > logicalSize) {
            throw IllegalStateException("Short read at $offset: wanted $length of $logicalSize")
        }
        val out = ByteArray(length)
        var done = 0
        synchronized(raf) {
            while (done < length) {
                val logical = offset.toLong() + done
                val extent = extents.firstOrNull { logical >= it.logicalStart && logical < it.logicalStart + it.length }
                    ?: throw IllegalStateException("No CAR extent at logical offset $logical")
                val within = (logical - extent.logicalStart).toInt()
                val take = minOf(extent.length - within, (length - done).toLong()).toInt()
                raf.seek(extent.fileStart + within)
                raf.readFully(out, done, take)
                done += take
            }
        }
        return out
    }

    fun close() = synchronized(raf) { runCatching { raf.close() } }

    private fun index(raf: RandomAccessFile): List<Extent> {
        val fileLen = raf.length()
        if (fileLen == 0L) return listOf(Extent(0, 0, 0))
        raf.seek(0)
        val prefix = ByteArray(minOf(fileLen, 4096L).toInt())
        raf.readFully(prefix)
        val headerLen = readVarint(prefix, 0) ?: return raw(fileLen)
        // A CAR header is a small dag-cbor map carrying "version": fail open to raw, as
        // stripCarContainer does, and let the FEE layer judge the bytes.
        val headerStart = varintEnd(prefix, 0)
        if (headerLen.value <= 0 || headerLen.value > 4096 || headerStart + headerLen.value > prefix.size) {
            return raw(fileLen)
        }
        val header = prefix.copyOfRange(headerStart, headerStart + headerLen.value.toInt())
        if (!containsVersion1(header)) return raw(fileLen)

        val extents = mutableListOf<Extent>()
        var logical = 0L
        var pos = headerStart + headerLen.value
        while (pos < fileLen) {
            raf.seek(pos)
            val frameLen = readVarintFile(raf) ?: throw IOException("Truncated CAR frame length at $pos")
            val cidStart = raf.filePointer
            val cid = parseCidFile(raf) ?: throw IOException("Truncated CAR CID at $cidStart")
            val payloadStart = raf.filePointer
            val payloadLen = frameLen.value - (payloadStart - cidStart)
            if (payloadLen < 0 || payloadStart + payloadLen > fileLen) {
                throw IOException("Truncated CAR block at $payloadStart")
            }
            when (cid.first) {
                RAW_CODEC -> {
                    extents += Extent(logical, payloadStart, payloadLen)
                    logical += payloadLen
                }
                DAG_PB_CODEC -> Unit // directory node: not part of the blob, as in stripCarContainer
                else -> throw IOException("Unsupported CAR block codec 0x${cid.first.toString(16)}")
            }
            pos = payloadStart + payloadLen
        }
        if (extents.isEmpty()) throw IOException("CAR piece contains no raw blocks")
        return extents
    }

    private fun raw(fileLen: Long) = listOf(Extent(0, 0, fileLen))

    private data class Varint(val value: Long, val next: Int)

    private fun readVarint(data: ByteArray, offset: Int): Varint? {
        var value = 0L
        var shift = 0
        var pos = offset
        while (pos < data.size && pos - offset < 10) {
            val b = data[pos].toInt() and 0xFF
            value = value or ((b and 0x7F).toLong() shl shift)
            pos++
            if (b and 0x80 == 0) return Varint(value, pos)
            shift += 7
        }
        return null
    }

    private fun varintEnd(data: ByteArray, offset: Int): Int = readVarint(data, offset)?.next ?: offset

    private fun readVarintFile(raf: RandomAccessFile): Varint? {
        var value = 0L
        var shift = 0
        repeat(10) {
            val b = raf.read()
            if (b < 0) return null
            value = value or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return Varint(value, 0)
            shift += 7
        }
        return null
    }

    /** Returns (codec, total CID length) after consuming a CIDv1 from [raf]. */
    private fun parseCidFile(raf: RandomAccessFile): Pair<Long, Long>? {
        val start = raf.filePointer
        val version = readVarintFile(raf) ?: return null
        if (version.value != 1L) return null
        val codec = readVarintFile(raf) ?: return null
        readVarintFile(raf) ?: return null // multihash code
        val digestLen = readVarintFile(raf) ?: return null
        if (digestLen.value <= 0 || digestLen.value > 128) return null
        raf.seek(raf.filePointer + digestLen.value)
        return codec.value to (raf.filePointer - start)
    }

    private fun containsVersion1(header: ByteArray): Boolean {
        val pattern = byteArrayOf(0x67) + "version".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x01)
        if (header.size < pattern.size) return false
        outer@ for (start in 0..header.size - pattern.size) {
            for (i in pattern.indices) if (header[start + i] != pattern[i]) continue@outer
            return true
        }
        return false
    }

    private companion object {
        const val RAW_CODEC = 0x55L
        const val DAG_PB_CODEC = 0x70L
    }
}

/**
 * Media3 [DataSource] that decrypts a Scheme 2 FEE blob on demand.
 *
 * Each read decrypts only the STREAM chunk(s) overlapping the requested plaintext range
 * (via [Fee.decryptRangeWithKek] / [Fee.decryptRangeWithCek]); the last decrypted chunk is
 * cached so sequential reads do not re-decrypt it. Seeking is a position change — no bytes
 * outside the target chunk are touched.
 *
 * Callers must only construct this for seekable blobs: [Fee.ALG_STREAM] with a declared
 * plaintext length at or under 2 GiB. Everything else belongs on the staged-file path
 * (see `MediaStager.prepareStreaming`).
 */
@OptIn(UnstableApi::class)
class FeeDataSource(
    private val source: CarFeeRangeSource,
    private val key: ByteArray,
    private val keyIsKek: Boolean,
    private val plaintextLength: Long,
) : BaseDataSource(/* isNetwork = */ false) {

    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    private var chunkSize = Fee.DEFAULT_CHUNK_SIZE
    private var cachedChunkStart = -1L
    private var cachedChunk: ByteArray? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val length = begin(dataSpec.position, dataSpec.length)
        transferStarted(dataSpec)
        return length
    }

    /** [open] without the Media3 transfer bookkeeping, so the read path is unit-testable. */
    internal fun begin(startPosition: Long, requestedLength: Long): Long {
        val env = try {
            Fee.parseEnvelope(source.readAt(0, minOf(source.size(), ENVELOPE_READ_BYTES)))
        } catch (e: Exception) {
            throw IOException("Invalid FEE envelope", e)
        }
        require(env.alg == Fee.ALG_STREAM) { "FeeDataSource requires Scheme 2 (STREAM), got alg ${env.alg}" }
        chunkSize = env.chunkSize
        position = startPosition
        if (position >= plaintextLength) {
            remaining = 0
            opened = true
            return 0
        }
        remaining = if (requestedLength != C.LENGTH_UNSET.toLong()) {
            minOf(requestedLength, plaintextLength - position)
        } else {
            plaintextLength - position
        }
        opened = true
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val want = minOf(length.toLong(), remaining).toInt()
        val chunkStart = (position / chunkSize) * chunkSize
        val chunk = cachedChunk?.takeIf { cachedChunkStart == chunkStart } ?: run {
            val len = minOf(chunkSize.toLong(), plaintextLength - chunkStart).toInt()
            val plain = try {
                if (keyIsKek) {
                    Fee.decryptRangeWithKek(source, chunkStart.toInt(), len, key)
                } else {
                    Fee.decryptRangeWithCek(source, chunkStart.toInt(), len, key)
                }
            } catch (e: Exception) {
                throw IOException("FEE range decryption failed at plaintext offset $chunkStart", e)
            }
            cachedChunkStart = chunkStart
            cachedChunk = plain
            plain
        }
        val within = (position - chunkStart).toInt()
        val take = minOf(want, chunk.size - within)
        System.arraycopy(chunk, within, buffer, offset, take)
        position += take
        remaining -= take
        bytesTransferred(take)
        return take
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        cachedChunk = null
        cachedChunkStart = -1
        source.close()
        key.fill(0)
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private companion object {
        const val ENVELOPE_READ_BYTES = 1024 * 1024
    }
}
