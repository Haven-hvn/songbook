package app.ipfsmedia.core.player

import haven.mobile.core.cache.PieceByteSource
import dev.ic.kotlin.cbor.CborEncoder
import dev.ic.kotlin.cbor.CborValue
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlin.random.Random

/**
 * CAR shapes produced by uploaders other than haven-cli (Kubo, ipfs-car,
 * raw-leaves=false imports, shuffled CAR exports). Streaming requires the
 * fast index to succeed: a null index falls back to sequential scanning,
 * which demand-fetches every block before a tail (`moov`) read can serve.
 */
class CarVarietyStreamingTest {

    private class InMemoryPiece(private val data: ByteArray) : PieceByteSource {
        val readOffsets = mutableListOf<Long>()
        override val totalBytes: Long get() = data.size.toLong()
        override fun readAt(offset: Long, length: Int): ByteArray {
            readOffsets += offset
            if (offset < 0 || offset > data.size) throw IOException("read [$offset,${offset + length}) of ${data.size}")
            // Short read at EOF, as a real piece source returns what it has.
            return data.copyOfRange(offset.toInt(), minOf(offset + length, data.size.toLong()).toInt())
        }
        override fun awaitTotalBytes(): Long = data.size.toLong()
        override fun close() {}
    }

    private fun blob(size: Int = 120_000): ByteArray = ByteArray(size) { ((it * 31 + 7) % 251).toByte() }

    /** Tail-moov MP4-shaped payload: ftyp, mdat..., moov at the very end. */
    private fun tailMoovMp4(size: Int = 120_000): ByteArray {
        val b = blob(size)
        fun box(at: Int, type: String, len: Int) {
            b[at] = (len ushr 24).toByte(); b[at + 1] = (len ushr 16).toByte()
            b[at + 2] = (len ushr 8).toByte(); b[at + 3] = len.toByte()
            type.toByteArray().copyInto(b, at + 4)
        }
        box(0, "ftyp", 24); box(24, "mdat", size - 24 - 40); box(size - 40, "moov", 40)
        return b
    }

    private fun assertStreams(car: ByteArray, blob: ByteArray, label: String) {
        val piece = InMemoryPiece(car)
        val extents = CarFastIndex.tryIndex({ o, l -> piece.readAt(o, l) }, car.size.toLong())
        assertNotNull(extents, "$label: fast index declined; tail reads would scan/fetch every block")
        assertEquals(blob.size.toLong(), extents!!.sumOf { it.length }, "$label: extent total")
        val source = ProgressiveCarFeeRangeSource(InMemoryPiece(car))
        assertArrayEquals(blob.copyOfRange(0, 500), source.readAt(0L, 500), "$label head")
        assertArrayEquals(blob.copyOfRange(blob.size - 500, blob.size), source.readAt((blob.size - 500).toLong(), 500), "$label tail")
        val mid = blob.size / 2
        assertArrayEquals(blob.copyOfRange(mid, mid + 500), source.readAt(mid.toLong(), 500), "$label mid")
        source.close()
    }

    // ---------- shapes ----------

    @Test fun `Kubo DFS order root then intermediate then its leaves`() {
        val b = blob(); assertStreams(carDfsOrder(b, leaf = 4096, group = 4), b, "dfs")
    }

    @Test fun `interleaved leaf groups with trailing root`() {
        val b = blob(); assertStreams(carInterleavedTrailing(b, leaf = 4096, group = 4), b, "interleaved")
    }

    @Test fun `dag-pb leaves trailing root raw-leaves false`() {
        val b = blob(); assertStreams(carDagPbLeaves(b, leaf = 4096, rootFirst = false), b, "dagpb-leaves")
    }

    @Test fun `dag-pb leaves root first`() {
        val b = blob(); assertStreams(carDagPbLeaves(b, leaf = 4096, rootFirst = true), b, "dagpb-leaves-rootfirst")
    }

    @Test fun `single dag-pb root with inline data small file`() {
        val b = blob(3_000); assertStreams(carSingleInline(b), b, "inline")
    }

    @Test fun `real UnixFS fields cumulative Tsize trailing root`() {
        val b = blob(); assertStreams(carRealUnixFs(b, leaf = 4096, group = 4, rootFirst = false), b, "real-unixfs")
    }

    @Test fun `real UnixFS fields cumulative Tsize root first DFS`() {
        val b = blob(); assertStreams(carRealUnixFs(b, leaf = 4096, group = 4, rootFirst = true), b, "real-unixfs-dfs")
    }

    @Test fun `variable rabin-like leaf sizes trailing root`() {
        val b = blob(); assertStreams(carVariableLeaves(b), b, "variable")
    }

    @Test fun `shuffled block order root in middle`() {
        // No lazy reader can know leaf order before the root arrives, so this
        // asserts the DAG-order index itself: a tail seek triggers it, after
        // which head/mid reads are exact (not CAR arrival order).
        val b = blob(); val car = carShuffled(b, leaf = 4096)
        val extents = CarFastIndex.tryIndex({ o, l -> InMemoryPiece(car).readAt(o, l) }, car.size.toLong())
        assertNotNull(extents, "shuffled: DAG-order index declined")
        assertEquals(b.size.toLong(), extents!!.sumOf { it.length })
        val source = ProgressiveCarFeeRangeSource(InMemoryPiece(car))
        assertArrayEquals(b.copyOfRange(b.size - 500, b.size), source.readAt((b.size - 500).toLong(), 500), "shuffled tail")
        assertArrayEquals(b.copyOfRange(0, 500), source.readAt(0L, 500), "shuffled head")
        source.close()
    }

    @Test fun `three level tree trailing root`() {
        val b = blob(); assertStreams(carDeepTree(b, leaf = 997, group = 3), b, "deep")
    }

    @Test fun `tail moov mp4 in Kubo DFS CAR`() {
        val b = tailMoovMp4(); assertStreams(carDfsOrder(b, leaf = 8192, group = 4), b, "mp4-dfs")
    }

    @Test fun `tail moov mp4 in dag-pb leaf CAR`() {
        val b = tailMoovMp4(); assertStreams(carDagPbLeaves(b, leaf = 8192, rootFirst = false), b, "mp4-dagpb")
    }

    // ---------- CAR builders (faithful UnixFS) ----------

    private fun chunks(b: ByteArray, leaf: Int): List<ByteArray> {
        val out = mutableListOf<ByteArray>(); var p = 0
        while (p < b.size) { val e = minOf(p + leaf, b.size); out += b.copyOfRange(p, e); p = e }
        return out
    }

    /** UnixFS Data message: type=File(2), optional Data, filesize, blocksizes. */
    private fun unixFs(data: ByteArray? = null, fileSize: Long? = null, blockSizes: List<Long> = emptyList()): ByteArray {
        val o = ByteArrayOutputStream()
        writeProtoVarintField(o, 1, 2)
        if (data != null) writeProtoBytes(o, 2, data)
        if (fileSize != null) writeProtoVarintField(o, 3, fileSize)
        for (s in blockSizes) writeProtoVarintField(o, 4, s)
        return o.toByteArray()
    }

    /** dag-pb PBNode. Tsize per link = cumulative serialized DAG size of target. */
    private fun pbNode(data: ByteArray, links: List<Triple<ByteArray, Long, Long>>): ByteArray {
        val o = ByteArrayOutputStream()
        writeProtoBytes(o, 1, data)
        for ((hash, tsize, _) in links) {
            val l = ByteArrayOutputStream()
            writeProtoBytes(l, 1, hash); writeProtoVarintField(l, 3, tsize)
            writeProtoBytes(o, 2, l.toByteArray())
        }
        return o.toByteArray()
    }

    private fun rawLinks(leaves: List<ByteArray>) = leaves.map { Triple(cid(RAW, it), it.size.toLong(), it.size.toLong()) }

    private fun carDfsOrder(b: ByteArray, leaf: Int, group: Int): ByteArray {
        val leaves = chunks(b, leaf)
        val groups = leaves.chunked(group)
        val inters = groups.map { g -> pbNode(unixFs(fileSize = g.sumOf { it.size }.toLong(), blockSizes = g.map { it.size.toLong() }), rawLinks(g)) }
        // cumulative Tsize of an intermediate = its serialized size + leaf sizes
        val root = pbNode(
            unixFs(fileSize = b.size.toLong(), blockSizes = groups.map { g -> g.sumOf { it.size }.toLong() }),
            inters.mapIndexed { i, n -> Triple(cid(DAG_PB, n), n.size + groups[i].sumOf { it.size }.toLong(), groups[i].sumOf { it.size }.toLong()) },
        )
        val out = ByteArrayOutputStream(); writeCarHeader(out)
        writeFrame(out, DAG_PB, root)
        groups.forEachIndexed { i, g ->
            writeFrame(out, DAG_PB, inters[i])
            for (l in g) writeFrame(out, RAW, l)
        }
        return out.toByteArray()
    }

    private fun carInterleavedTrailing(b: ByteArray, leaf: Int, group: Int): ByteArray {
        val leaves = chunks(b, leaf)
        val groups = leaves.chunked(group)
        val inters = groups.map { g -> pbNode(unixFs(fileSize = g.sumOf { it.size }.toLong(), blockSizes = g.map { it.size.toLong() }), rawLinks(g)) }
        val root = pbNode(
            unixFs(fileSize = b.size.toLong(), blockSizes = groups.map { g -> g.sumOf { it.size }.toLong() }),
            inters.mapIndexed { i, n -> Triple(cid(DAG_PB, n), n.size + groups[i].sumOf { it.size }.toLong(), groups[i].sumOf { it.size }.toLong()) },
        )
        val out = ByteArrayOutputStream(); writeCarHeader(out)
        groups.forEachIndexed { i, g ->
            for (l in g) writeFrame(out, RAW, l)
            writeFrame(out, DAG_PB, inters[i])
        }
        writeFrame(out, DAG_PB, root)
        return out.toByteArray()
    }

    private fun carDagPbLeaves(b: ByteArray, leaf: Int, rootFirst: Boolean): ByteArray {
        val leaves = chunks(b, leaf).map { pbNode(unixFs(data = it, fileSize = it.size.toLong()), emptyList()) }
        val root = pbNode(
            unixFs(fileSize = b.size.toLong(), blockSizes = chunks(b, leaf).map { it.size.toLong() }),
            leaves.mapIndexed { i, n -> Triple(cid(DAG_PB, n), n.size.toLong(), chunks(b, leaf)[i].size.toLong()) },
        )
        val out = ByteArrayOutputStream(); writeCarHeader(out)
        if (rootFirst) writeFrame(out, DAG_PB, root)
        for (n in leaves) writeFrame(out, DAG_PB, n)
        if (!rootFirst) writeFrame(out, DAG_PB, root)
        return out.toByteArray()
    }

    private fun carSingleInline(b: ByteArray): ByteArray {
        val root = pbNode(unixFs(data = b, fileSize = b.size.toLong()), emptyList())
        val out = ByteArrayOutputStream(); writeCarHeader(out)
        writeFrame(out, DAG_PB, root)
        return out.toByteArray()
    }

    private fun carRealUnixFs(b: ByteArray, leaf: Int, group: Int, rootFirst: Boolean): ByteArray =
        if (rootFirst) carDfsOrder(b, leaf, group) else {
            val leaves = chunks(b, leaf)
            val groups = leaves.chunked(group)
            val inters = groups.map { g -> pbNode(unixFs(fileSize = g.sumOf { it.size }.toLong(), blockSizes = g.map { it.size.toLong() }), rawLinks(g)) }
            val root = pbNode(
                unixFs(fileSize = b.size.toLong(), blockSizes = groups.map { g -> g.sumOf { it.size }.toLong() }),
                inters.mapIndexed { i, n -> Triple(cid(DAG_PB, n), n.size + groups[i].sumOf { it.size }.toLong(), groups[i].sumOf { it.size }.toLong()) },
            )
            val out = ByteArrayOutputStream(); writeCarHeader(out)
            for (l in leaves) writeFrame(out, RAW, l)
            for (n in inters) writeFrame(out, DAG_PB, n)
            writeFrame(out, DAG_PB, root)
            out.toByteArray()
        }

    private fun carVariableLeaves(b: ByteArray): ByteArray {
        val rnd = Random(42); val leaves = mutableListOf<ByteArray>(); var p = 0
        while (p < b.size) { val e = minOf(p + 1000 + rnd.nextInt(9000), b.size); leaves += b.copyOfRange(p, e); p = e }
        val root = pbNode(unixFs(fileSize = b.size.toLong(), blockSizes = leaves.map { it.size.toLong() }), rawLinks(leaves))
        val out = ByteArrayOutputStream(); writeCarHeader(out)
        for (l in leaves) writeFrame(out, RAW, l)
        writeFrame(out, DAG_PB, root)
        return out.toByteArray()
    }

    private fun carShuffled(b: ByteArray, leaf: Int): ByteArray {
        val leaves = chunks(b, leaf)
        val root = pbNode(unixFs(fileSize = b.size.toLong(), blockSizes = leaves.map { it.size.toLong() }), rawLinks(leaves))
        val frames = mutableListOf<Pair<Long, ByteArray>>()
        for (l in leaves) frames += RAW to l
        frames.add(frames.size / 2, DAG_PB to root)
        frames.shuffle(Random(7))
        // ensure root is not first/last after shuffle deterministically
        val ri = frames.indexOfFirst { it.first == DAG_PB }
        if (ri == 0 || ri == frames.lastIndex) { val r = frames.removeAt(ri); frames.add(frames.size / 2, r) }
        val out = ByteArrayOutputStream(); writeCarHeader(out)
        for ((c, payload) in frames) writeFrame(out, c, payload)
        return out.toByteArray()
    }

    private fun carDeepTree(b: ByteArray, leaf: Int, group: Int): ByteArray {
        val leaves = chunks(b, leaf)
        // Build bottom-up: leaves -> L1 -> L2 -> root, frames: leaves, L1, L2, root
        var cur: List<Pair<ByteArray, Long>> = leaves.map { it to it.size.toLong() }
        var curIsLeaf = true
        val dagFrames = mutableListOf<ByteArray>()
        while (cur.size > 1) {
            val groups = cur.chunked(group)
            val next = mutableListOf<Pair<ByteArray, Long>>()
            for (g in groups) {
                val links = g.map { (payload, fileBytes) ->
                    Triple(cid(if (curIsLeaf) RAW else DAG_PB, payload), if (curIsLeaf) payload.size.toLong() else payload.size + fileBytes, fileBytes)
                }
                val node = pbNode(unixFs(fileSize = g.sumOf { it.second }, blockSizes = g.map { it.second }), links)
                dagFrames += node
                next += node to g.sumOf { it.second }
            }
            cur = next; curIsLeaf = false
        }
        val out = ByteArrayOutputStream(); writeCarHeader(out)
        for (l in leaves) writeFrame(out, RAW, l)
        for (n in dagFrames) writeFrame(out, DAG_PB, n)
        return out.toByteArray()
    }

    // ---------- low-level ----------

    private fun writeCarHeader(out: ByteArrayOutputStream) {
        val header = CborEncoder.encode(CborValue.CborMap(linkedMapOf(
            CborValue.CborTextString("roots") to CborValue.CborArray(emptyList()),
            CborValue.CborTextString("version") to CborValue.CborUnsigned(1L))))
        out.write(varint(header.size.toLong())); out.write(header)
    }
    private fun writeFrame(out: ByteArrayOutputStream, codec: Long, payload: ByteArray) {
        val c = cid(codec, payload); out.write(varint((c.size + payload.size).toLong())); out.write(c); out.write(payload)
    }
    private fun multihash(payload: ByteArray): ByteArray {
        val d = MessageDigest.getInstance("SHA-256").digest(payload)
        val o = ByteArrayOutputStream(); o.write(varint(0x12)); o.write(varint(d.size.toLong())); o.write(d); return o.toByteArray()
    }
    private fun cid(codec: Long, payload: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(); o.write(varint(1)); o.write(varint(codec)); o.write(multihash(payload)); return o.toByteArray()
    }
    private fun writeProtoBytes(out: ByteArrayOutputStream, field: Int, bytes: ByteArray) {
        out.write(varint(((field shl 3) or 2).toLong())); out.write(varint(bytes.size.toLong())); out.write(bytes)
    }
    private fun writeProtoVarintField(out: ByteArrayOutputStream, field: Int, value: Long) {
        out.write(varint((field shl 3).toLong())); out.write(varint(value))
    }
    private fun varint(value: Long): ByteArray {
        val o = ByteArrayOutputStream(); var v = value
        do { var byte = (v and 0x7F).toInt(); v = v ushr 7; if (v != 0L) byte = byte or 0x80; o.write(byte) } while (v != 0L)
        return o.toByteArray()
    }

    private companion object { const val RAW = 0x55L; const val DAG_PB = 0x70L }
}
