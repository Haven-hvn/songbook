package app.ipfsmedia.core.player

import app.ipfsmedia.core.library.LibraryRepository
import cloud.filecoin.foc.cache.PieceRef
import cloud.filecoin.foc.cache.PieceTransform
import haven.mobile.core.cache.CacheSpace
import haven.mobile.core.cache.HavenCache
import haven.mobile.core.cache.PlaintextSpool
import haven.mobile.core.cache.UnlockedStore
import haven.mobile.core.cache.mirror.MediaRepository
import haven.mobile.core.crypto.AesKeyCache
import haven.mobile.core.crypto.HavenCipher
import haven.mobile.core.domain.MediaItem
import haven.mobile.core.domain.error.HavenError
import haven.mobile.core.haven.aol.HavenAol
import haven.mobile.core.wallet.WalletSession
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MediaStagerWorkflowTest {

    @TempDir
    lateinit var tempDir: File

    private val scope = CoroutineScope(SupervisorJob())
    private val walletAddress = MutableStateFlow<String?>(WALLET)

    private lateinit var fakeCache: FakeHavenCache
    private lateinit var fakeUnlocked: FakeUnlockedStore
    private lateinit var fakeSpool: FakePlaintextSpool
    private lateinit var fakeAol: FakeHavenAol
    private lateinit var aesKeyCache: AesKeyCache
    private lateinit var libraryRepository: LibraryRepository
    private lateinit var mediaRepository: MediaRepository
    private lateinit var walletSession: WalletSession
    private lateinit var artwork: ArtworkStore
    private lateinit var stager: MediaStager

    private val item = record("album-1", gated = true, pieceCid = "piece-album-1")
    private val rawBytes = byteArrayOf(10, 20, 30, 40, 50)
    private val testKey = ByteArray(32) { 0x5A }
    private val expectedPlain = ByteArray(rawBytes.size) { (rawBytes[it].toInt() xor 0x5A).toByte() }

    @BeforeEach
    fun setUp() {
        fakeCache = FakeHavenCache(keepUnlocked = true, remotePieces = mutableMapOf(item.pieceRef!!.pieceCid to rawBytes))
        fakeUnlocked = FakeUnlockedStore(File(tempDir, "unlocked"))
        fakeSpool = FakePlaintextSpool(File(tempDir, "spool"))
        fakeAol = FakeHavenAol(result = Result.success(testKey))
        aesKeyCache = AesKeyCache()

        val stateFlow = MutableStateFlow(catalogue(item, member = true))
        libraryRepository = mockk(relaxed = true) {
            every { state } returns stateFlow
            every { mediaItem(item.id) } returns item
        }
        mediaRepository = mockk(relaxed = true) {
            coEvery { cachedChapters(any(), any()) } returns emptyList()
        }
        walletSession = mockk(relaxed = true) {
            every { address } returns walletAddress
        }
        artwork = mockk(relaxed = true) {
            coEvery { extract(any(), any(), any()) } returns null
        }

        stager = MediaStager(
            havenAol = fakeAol,
            havenCache = fakeCache,
            unlockedStore = fakeUnlocked,
            havenCipher = XorCipher,
            plaintextSpool = fakeSpool,
            aesKeyCache = aesKeyCache,
            mediaRepository = mediaRepository,
            libraryRepository = libraryRepository,
            walletSession = walletSession,
            artwork = artwork,
            scope = scope,
        )
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `signature or canister failure happens BEFORE piece fetch so zero bandwidth is wasted`() = runBlocking {
        fakeAol.result = Result.failure(HavenError.SigningFailed("User rejected signature"))
        stager.approveSignature(item.id)

        val ex = assertThrows(StagingException::class.java) {
            runBlocking { stager.stage(StageRequest(item.id)) }
        }

        assertEquals("SIGNING_FAILED", ex.code)
        assertEquals(1, fakeAol.decryptCalls)
        assertEquals(0, fakeCache.fetchCalls, "Should never download the piece when key acquisition fails")
    }

    @Test
    fun `already-downloaded piece is preserved when signature or canister fails, so retry skips download`() = runBlocking {
        // Simulate a piece already downloaded into HavenCache (e.g., via background Download).
        fakeCache.fetch(item.pieceRef!!)
        assertEquals(1, fakeCache.fetchCalls)
        assertTrue(fakeCache.exists(item.pieceRef!!.pieceCid))

        // First play attempt: canister/signing fails.
        fakeAol.result = Result.failure(HavenError.CanisterCallFailed("Canister timeout"))
        stager.approveSignature(item.id)
        val ex = assertThrows(StagingException::class.java) {
            runBlocking { stager.stage(StageRequest(item.id)) }
        }
        assertEquals("CANISTER_CALL_FAILED", ex.code)

        // Crucial invariant: the downloaded piece is STILL in HavenCache and was not re-fetched or deleted!
        assertTrue(fakeCache.exists(item.pieceRef!!.pieceCid))
        assertEquals(1, fakeCache.fetchCalls)
        assertEquals(0, fakeCache.availabilityProbes, "Local cache hit should skip remote availability probe")

        // Second attempt: canister recovers; staging succeeds with ZERO additional network piece fetches!
        fakeAol.result = Result.success(testKey)
        stager.approveSignature(item.id)
        val playable = stager.stage(StageRequest(item.id))

        assertEquals(1, fakeCache.fetchCalls, "Retry must reuse cached piece without downloading again")
        assertArrayEquals(expectedPlain, playable.readBytes())
        assertTrue(fakeUnlocked.exists(item.pieceRef!!.pieceCid))
    }

    @Test
    fun `acquired key is cached across download failure so retry does not prompt wallet again`() = runBlocking {
        fakeCache.failNextFetch = HavenError.NetworkError("Connection reset by peer")
        stager.approveSignature(item.id)

        val ex = assertThrows(StagingException::class.java) {
            runBlocking { stager.stage(StageRequest(item.id)) }
        }
        assertEquals("NETWORK_ERROR", ex.code)
        assertEquals(1, fakeAol.decryptCalls)
        assertFalse(stager.needsSignature(item.id), "Key was already acquired and cached")

        // Retry without calling approveSignature again: key is reused from AesKeyCache!
        stager.clearFailure(item.id)
        val playable = stager.stage(StageRequest(item.id))

        assertEquals(1, fakeAol.decryptCalls, "Must not call wallet/canister a second time")
        assertEquals(2, fakeCache.fetchCalls)
        assertArrayEquals(expectedPlain, playable.readBytes())
    }

    @Test
    fun `unlocked mode writes to UnlockedStore while spool mode writes to PlaintextSpool`() = runBlocking {
        // 1. Unlocked mode (keepUnlocked = true)
        stager.approveSignature(item.id)
        val unlockedFile = stager.stage(StageRequest(item.id))
        assertTrue(fakeUnlocked.exists(item.pieceRef!!.pieceCid))
        assertFalse(fakeSpool.exists(item.pieceRef!!.pieceCid))
        assertArrayEquals(expectedPlain, unlockedFile.readBytes())

        // 2. Switch to ciphertext-only mode (keepUnlocked = false)
        fakeCache.keepUnlocked = false
        fakeUnlocked.clearFor(WALLET)
        stager.forgetAll()

        // Key is still in AesKeyCache and raw piece is still in HavenCache -> zero network calls!
        val spooledFile = stager.stage(StageRequest(item.id))
        assertEquals(1, fakeCache.fetchCalls, "Switching keepUnlocked off keeps raw piece in HavenCache")
        assertEquals(1, fakeAol.decryptCalls)
        assertTrue(fakeSpool.exists(item.pieceRef!!.pieceCid))
        assertArrayEquals(expectedPlain, spooledFile.readBytes())
    }

    // ── Test Doubles ────────────────────────────────────────────────────────────────────────

    private object XorCipher : HavenCipher {
        override suspend fun decrypt(key: ByteArray, ciphertext: ByteArray, aad: ByteArray?) =
            Result.success(ByteArray(ciphertext.size) { (ciphertext[it].toInt() xor key[0].toInt()).toByte() })

        override fun decryptStream(key: ByteArray, ciphertext: Flow<ByteArray>, aad: ByteArray?): Flow<ByteArray> =
            ciphertext.map { chunk -> ByteArray(chunk.size) { (chunk[it].toInt() xor key[0].toInt()).toByte() } }
    }

    private class FakeHavenAol(var result: Result<ByteArray>) : HavenAol {
        var decryptCalls = 0
        override val canisterId: String = "test-canister"

        override suspend fun decrypt(item: MediaItem, session: WalletSession): Result<ByteArray> {
            decryptCalls++
            return result
        }

        override suspend fun hasCachedKey(item: MediaItem): Boolean = false
        override suspend fun decryptAll(
            items: List<MediaItem>,
            session: WalletSession,
            onProgress: suspend (Int, Int) -> Unit,
        ): List<Result<ByteArray>> = items.map { decrypt(it, session) }

        override suspend fun verificationKey(): Result<ByteArray> = Result.success(ByteArray(48))
        override suspend fun attestationPublicKey(): Result<ByteArray> = Result.success(ByteArray(32))
        override suspend fun clearFor(walletAddress: String) = Unit
    }

    private class FakeHavenCache(
        var keepUnlocked: Boolean,
        private val remotePieces: Map<String, ByteArray>,
    ) : HavenCache {
        private val stored = LinkedHashMap<String, ByteArray>()
        var fetchCalls = 0
        var availabilityProbes = 0
        var failNextFetch: Throwable? = null

        override suspend fun get(ref: PieceRef): Result<ByteArray> =
            fetch(ref).map { stored.getValue(ref.pieceCid) }

        override fun stream(ref: PieceRef): Flow<ByteArray> = flow {
            val bytes = stored[ref.pieceCid] ?: run {
                fetch(ref).getOrThrow()
                stored.getValue(ref.pieceCid)
            }
            emit(bytes)
        }

        override suspend fun file(ref: PieceRef, transform: PieceTransform?): Result<File> =
            Result.failure(UnsupportedOperationException("MediaStager should use fetch + stream, not file(transform)"))

        override suspend fun storesUnlocked(): Boolean = keepUnlocked

        override suspend fun isAvailable(ref: PieceRef): Boolean {
            availabilityProbes++
            return ref.pieceCid in stored || ref.pieceCid in remotePieces
        }

        override suspend fun exists(pieceCid: String): Boolean = pieceCid in stored

        override suspend fun fetch(ref: PieceRef): Result<Unit> {
            fetchCalls++
            failNextFetch?.let { err ->
                failNextFetch = null
                return Result.failure(err)
            }
            val bytes = remotePieces[ref.pieceCid]
                ?: return Result.failure(HavenError.CacheMiss("Missing ${ref.pieceCid}"))
            stored[ref.pieceCid] = bytes
            return Result.success(Unit)
        }

        override suspend fun remove(pieceCid: String) {
            stored.remove(pieceCid)
        }

        override suspend fun space(): CacheSpace =
            CacheSpace(quotaBytes = 1_000_000L, usedBytes = stored.values.sumOf { it.size.toLong() }, itemCount = stored.size)

        override suspend fun clearFor(walletAddress: String) = stored.clear()
        override suspend fun clearUnlockedFor(walletAddress: String) = Unit
        override suspend fun clearExpiredFor(walletAddress: String) = Unit
    }

    private open class BaseFileStore(private val dir: File) {
        fun findFile(pieceCid: String): File? =
            File(dir, "$pieceCid.bin").takeIf { it.isFile && it.length() > 0 }

        suspend fun writeFile(
            pieceCid: String,
            chunks: Flow<ByteArray>,
            onBytesWritten: (Long) -> Unit,
        ): Result<File> = runCatching {
            dir.mkdirs()
            val target = File(dir, "$pieceCid.bin")
            var written = 0L
            target.outputStream().use { out ->
                chunks.collect { chunk ->
                    out.write(chunk)
                    written += chunk.size
                    onBytesWritten(written)
                }
            }
            target
        }

        fun evictFile(pieceCid: String) {
            File(dir, "$pieceCid.bin").delete()
        }

        fun clearDir() {
            dir.deleteRecursively()
        }

        fun bytesUsed(): Long =
            dir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    private class FakeUnlockedStore(dir: File) : BaseFileStore(dir), UnlockedStore {
        override suspend fun find(pieceCid: String): File? = findFile(pieceCid)
        override suspend fun exists(pieceCid: String): Boolean = findFile(pieceCid) != null
        override suspend fun write(pieceCid: String, chunks: Flow<ByteArray>, onBytesWritten: (Long) -> Unit): Result<File> =
            writeFile(pieceCid, chunks, onBytesWritten)
        override suspend fun evict(pieceCid: String) = evictFile(pieceCid)
        override suspend fun clearFor(walletAddress: String) = clearDir()
        override suspend fun usedBytes(): Long = bytesUsed()
    }

    private class FakePlaintextSpool(dir: File) : BaseFileStore(dir), PlaintextSpool {
        suspend fun exists(pieceCid: String): Boolean = findFile(pieceCid) != null
        override suspend fun find(pieceCid: String): File? = findFile(pieceCid)
        override suspend fun write(pieceCid: String, chunks: Flow<ByteArray>, onBytesWritten: (Long) -> Unit): Result<File> =
            writeFile(pieceCid, chunks, onBytesWritten)
        override suspend fun evict(pieceCid: String) = evictFile(pieceCid)
        override suspend fun clearFor(walletAddress: String) = clearDir()
        override suspend fun usedBytes(): Long = bytesUsed()
    }
}
