package app.ipfsmedia.core.player

import app.ipfsmedia.core.library.AccessState
import app.ipfsmedia.core.library.AppScope
import app.ipfsmedia.core.library.AudioChapter
import app.ipfsmedia.core.library.LibraryRepository
import app.ipfsmedia.core.library.PlaybackMode
import app.ipfsmedia.core.library.readId3Chapters
import cloud.filecoin.foc.cache.PieceRef
import haven.mobile.core.cache.HavenCache
import haven.mobile.core.cache.PlaintextSpool
import haven.mobile.core.cache.UnlockedStore
import haven.mobile.core.cache.mirror.CachedChapter
import haven.mobile.core.cache.mirror.MediaRepository
import haven.mobile.core.crypto.AesKeyCache
import haven.mobile.core.crypto.HavenCipher
import haven.mobile.core.crypto.stripCarContainer
import haven.mobile.core.domain.KeyGateVerdict
import haven.mobile.core.domain.MediaItem
import haven.mobile.core.domain.MediaKind
import haven.mobile.core.domain.error.HavenError
import haven.mobile.core.domain.gateKeyAcquisition
import haven.mobile.core.haven.aol.HavenAol
import haven.mobile.core.haven.aol.hasSessionKey
import haven.mobile.core.haven.aol.walletPieceKey
import haven.mobile.core.wallet.WalletSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What the player, or Download, asks to have made playable. */
data class StageRequest(
    val recordKey: String,
    /**
     * For a song: the file its start and end times were read from. If the record now points at a
     * different file the album was uploaded again, and staging refuses rather than play the
     * saved times against the wrong audio.
     */
    val expectedPieceCid: String? = null,
    /** STREAMING decrypts chunk-by-chunk as the player reads; STAGED writes a plaintext file first. */
    val playbackMode: PlaybackMode = PlaybackMode.STREAMING,
)

/** Published when an upload's file has become playable, with what was read from it. */
data class Staged(
    val recordKey: String,
    val pieceCid: String,
    /** An album's songs. Empty for a video, and for an album with no chapters. */
    val chapters: List<AudioChapter>,
    val durationMs: Long?,
)

/**
 * Modular, checkpointed staging workflow that resolves any upload to a playable local [File].
 *
 * Each step in the graph checks its backing store first (idempotent) and persists its own
 * output artifact before the next step runs, so a failure at any step never discards work
 * completed by another:
 *
 * ```
 * [0. Playable Lookup] ──(UnlockedStore / PlaintextSpool hit)────────────────────────▶ [4. Index & Emit]
 *        │ (miss)
 *        ▼
 * [1. Gate & Key Stage] ──▶ Access check + Availability check + Wallet sign + Canister
 *        │                  (Artifact: 32-byte key in AesKeyCache / EpochKeyStore)
 *        ▼
 * [2. Piece Fetch Stage] ─▶ foc-cache hit or network fetch
 *        │                  (Artifact: raw CAR piece in HavenCache)
 *        ▼
 * [3. Materialize Stage] ─▶ Strip CAR + AES-GCM decrypt ─▶ UnlockedStore or PlaintextSpool
 *        │                  (Artifact: playable file on disk)
 *        ▼
 * [4. Index & Emit] ──────▶ Parse ID3 chapters + extract cover art + notify listeners
 * ```
 *
 * Key properties of this design:
 *  - **Key acquisition never wastes bandwidth**: when neither key nor piece is local yet, the
 *    key is acquired *before* downloading so a rejected signature or canister error fails fast.
 *  - **Background downloads survive key failures**: raw pieces live in [HavenCache] separately
 *    from decrypted files ([UnlockedStore] / [PlaintextSpool]). If a piece was already fetched,
 *    a failed signature or canister call leaves the downloaded piece untouched on disk.
 *  - **Key caches survive download failures**: if acquiring the key succeeds and the subsequent
 *    download drops mid-way, retrying skips the wallet signature and canister call.
 *  - **No unsolicited wallet prompts**: gated items without a cached key pause at
 *    [StagingException.SIGNATURE_REQUIRED] until [approveSignature] grants explicit consent.
 */
@Singleton
class MediaStager @Inject constructor(
    private val havenAol: HavenAol,
    private val havenCache: HavenCache,
    private val unlockedStore: UnlockedStore,
    private val havenCipher: HavenCipher,
    private val plaintextSpool: PlaintextSpool,
    private val aesKeyCache: AesKeyCache,
    private val mediaRepository: MediaRepository,
    private val libraryRepository: LibraryRepository,
    private val walletSession: WalletSession,
    private val artwork: ArtworkStore,
    @AppScope private val scope: CoroutineScope,
) {
    private val _states = MutableStateFlow<Map<String, StageState>>(emptyMap())

    /** Per record key. A record with nothing in progress and nothing wrong is absent. */
    val states: StateFlow<Map<String, StageState>> = _states

    private val _staged = MutableSharedFlow<Staged>(extraBufferCapacity = 32)

    /** One event each time a file is confirmed playable through the workflow (not the in-memory fast path). */
    val staged: SharedFlow<Staged> = _staged

    private class Task(val job: Deferred<File>) {
        var waiters = 0
    }

    private class Ready(val wallet: String, val pieceCid: String, val file: File)

    private class RecentFailure(val error: StagingException, val atMillis: Long)

    /** Context shared across workflow stages for one staging request. */
    private data class StageContext(
        val recordKey: String,
        val wallet: String,
        val media: MediaItem,
        val piece: PieceRef,
    ) {
        val totalBytes: Long? get() = media.sizeBytes ?: piece.size.takeIf { it > 0 }
    }

    /** Guarded by itself. */
    private val tasks = HashMap<String, Task>()
    private val ready = ConcurrentHashMap<String, Ready>()
    private val consents: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val recentFailures = ConcurrentHashMap<String, RecentFailure>()

    /**
     * Returns the playable file for [request], running only the workflow stages whose artifacts
     * are not already present on the device.
     *
     * Safe to call from many places at once: requests for one record share one run, which is
     * cancelled only when the last caller waiting on it leaves.
     *
     * @throws StagingException with a stable code for every failure.
     */
    suspend fun stage(request: StageRequest): File {
        val key = request.recordKey
        fastPath(request)?.let { return it }
        recentFailures[key]?.let { recent ->
            // The player asks again for every queued song of one album; one answer is enough.
            if (System.currentTimeMillis() - recent.atMillis < FAILURE_MEMO_MS) throw recent.error
            recentFailures.remove(key, recent)
        }
        val task = synchronized(tasks) {
            val task = tasks[key] ?: Task(
                scope.async(Dispatchers.Default, start = CoroutineStart.LAZY) { executeWorkflow(request) },
            ).also { tasks[key] = it }
            task.waiters++
            task
        }
        try {
            return task.job.await()
        } finally {
            synchronized(tasks) {
                task.waiters--
                if (task.job.isCompleted || task.waiters <= 0) {
                    if (tasks[key] === task) tasks.remove(key)
                    if (!task.job.isCompleted) task.job.cancel()
                }
            }
        }
    }

    /**
     * Whether opening [recordKey] would have to ask the wallet for a signature: it is gated, and
     * neither a playable copy nor a key for it is already held. Costs no network call.
     */
    suspend fun needsSignature(recordKey: String): Boolean {
        val media = libraryRepository.mediaItem(recordKey) ?: return false
        val wallet = walletSession.address.value ?: return false
        return media.isEncrypted && !hasLocalPlayableOrKey(media, wallet)
    }

    /**
     * The user read the explanation and agreed to sign for [recordKey]. Good for one attempt:
     * the next staging of this record may go to the wallet, and no other.
     */
    fun approveSignature(recordKey: String) {
        consents += recordKey
        clearFailure(recordKey)
    }

    /** Forgets a failure or a pending signature request, so the next attempt starts clean. */
    fun clearFailure(recordKey: String) {
        recentFailures.remove(recordKey)
        _states.update { states ->
            if (states[recordKey] is StageState.Working) states else states - recordKey
        }
    }

    /** How one record should be opened by the player: a staged file, or a seekable FEE stream. */
    sealed interface StreamingPreparation {
        data class PlayFile(val file: File) : StreamingPreparation

        /** Gated media decrypted chunk-by-chunk from a shared [StreamingSession]. */
        class FeeStream(val session: StreamingSession) : StreamingPreparation

        /** Clear (unencrypted) media served straight from a shared [StreamingSession]. */
        class PlainStream(val session: StreamingSession) : StreamingPreparation
    }

    /** Live streaming sessions by record key; closed on [forget]/[forgetAll]. */
    private val streamingSessions = ConcurrentHashMap<String, StreamingSession>()

    private fun preparationFor(session: StreamingSession, encrypted: Boolean): StreamingPreparation =
        if (encrypted) StreamingPreparation.FeeStream(session) else StreamingPreparation.PlainStream(session)

    /**
     * Builds (or reuses) the [StreamingSession] for [ctx] over [source]: parses the FEE
     * envelope and unwraps the CEK exactly once, registers the session so ExoPlayer's
     * seek close/open cycles borrow it instead of restarting anything, and hooks verified
     * completion of the underlying piece to residency updates. Throws (closing [source])
     * when the blob is not a seekable Scheme 2 stream, so callers can fall back to staging.
     */
    private fun sessionPreparation(
        ctx: StageContext,
        request: StageRequest,
        contentKey: ByteArray?,
        source: dev.ic.kotlin.crypto.fee.FeeRangeSource,
        pieceSource: haven.mobile.core.cache.PieceByteSource?,
    ): StreamingPreparation {
        try {
            val session = if (ctx.media.isEncrypted) {
                val key = contentKey ?: throw IllegalStateException("encrypted piece without a key")
                val env = dev.ic.kotlin.crypto.fee.Fee.readEnvelope(source)
                val plaintextLength = env.plaintextLengthLong
                require(env.alg == dev.ic.kotlin.crypto.fee.Fee.ALG_STREAM && plaintextLength != null) {
                    "not a seekable Scheme 2 blob"
                }
                // Tag 96 wraps the CEK with the KEK; tag 16 uses the key directly as CEK.
                val cek = if (env.tag == FEE_TAG_ENCRYPT) env.unwrapCek(key) else key.copyOf()
                StreamingSession(
                    recordKey = ctx.recordKey,
                    pieceCid = ctx.piece.pieceCid,
                    source = source,
                    envelope = env,
                    cek = cek,
                    lengthBytes = plaintextLength,
                    pieceSource = pieceSource,
                    onVerifiedComplete = { onStreamingPieceVerified(ctx, request) },
                )
            } else {
                StreamingSession(
                    recordKey = ctx.recordKey,
                    pieceCid = ctx.piece.pieceCid,
                    source = source,
                    envelope = null,
                    cek = null,
                    lengthBytes = source.sizeLong(),
                    pieceSource = pieceSource,
                    onVerifiedComplete = { onStreamingPieceVerified(ctx, request) },
                )
            }
            val existing = streamingSessions.putIfAbsent(ctx.recordKey, session)
            if (existing != null) {
                session.close()
                return preparationFor(existing, ctx.media.isEncrypted)
            }
            return preparationFor(session, ctx.media.isEncrypted)
        } catch (e: Exception) {
            runCatching { (source as? java.io.Closeable)?.close() }
            throw e
        }
    }

    /**
     * The seekable transfer verified and installed the whole piece in the background:
     * refresh residency live, then materialize chapters/artwork from the cached piece.
     */
    private fun onStreamingPieceVerified(ctx: StageContext, request: StageRequest) {
        scope.launch {
            runCatching { mediaRepository.noteResidencyChanged(ctx.media.id) }
            runCatching { stage(request) }
        }
    }

    /**
     * Opens [request] for progressive playback when possible, staging to a file otherwise.
     *
     * Progressive means: key acquired and raw piece fetched exactly as in [stage], then the
     * player decrypts only the chunks it reads ([FeeStream]) instead of waiting for a whole
     * plaintext file. Falls back to [stage] for Scheme 1 blobs (not seekable), envelopes
     * without a declared plaintext length, and any piece whose CAR shape the range
     * source cannot index. Repeat opens for one record reuse its [StreamingSession], so
     * ExoPlayer's seek close/open cycles cost no re-fetch, re-parse, or re-unwrap.
     */
    suspend fun prepareStreaming(request: StageRequest): StreamingPreparation {
        if (request.playbackMode == PlaybackMode.STAGED) {
            return StreamingPreparation.PlayFile(stage(request))
        }
        fastPath(request)?.let { return StreamingPreparation.PlayFile(it) }
        val ctx = resolveContext(request)
        streamingSessions[request.recordKey]
            ?.takeIf { it.pieceCid == ctx.piece.pieceCid && !it.isClosed }
            ?.let { return preparationFor(it, ctx.media.isEncrypted) }
        findPlayableArtifact(ctx.piece.pieceCid)?.let { existing ->
            indexAndEmitStage(ctx, existing, newlyFetched = false)
            _states.update { it - request.recordKey }
            return StreamingPreparation.PlayFile(existing)
        }
        val contentKey = if (ctx.media.isEncrypted) ensureKeyStage(ctx) else null
        // Seekable streaming first: foc's demand-prioritized transfer serves the head,
        // a trailing container index, and the playhead on demand while the rest of the
        // piece downloads in the background. Only when that cannot open do we fall back
        // to fetching the whole piece before playback.
        if (!havenCache.exists(ctx.piece.pieceCid)) {
            trySeekableStreaming(ctx, request, contentKey)?.let { preparation ->
                _states.update { it - request.recordKey }
                return preparation
            }
        }
        ensurePieceCachedStage(ctx)
        val preparation = runCatching {
            val carFile = havenCache.file(ctx.piece).getOrThrow()
            sessionPreparation(ctx, request, contentKey, CarFeeRangeSource(carFile), pieceSource = null)
        }.getOrElse {
            Timber.tag(TAG).i("progressive playback unavailable for %s, staging instead: %s", request.recordKey, it.message)
            return StreamingPreparation.PlayFile(stage(request))
        }
        // Chapters and artwork are read from a staged file; materialize in the background so
        // album expansion and cover art still arrive, just after playback has started.
        if (ctx.media.kind == MediaKind.AUDIO || ctx.media.kind == MediaKind.VIDEO) {
            scope.launch { runCatching { stage(request) } }
        }
        return preparation
    }

    /**
     * Attempts seekable streaming playback for a not-yet-cached piece: foc-cache's
     * demand-prioritized multi-provider transfer serves any offset the extractor or
     * playhead asks for (head, trailing index, seek target) while the rest downloads
     * in the background and still verifies the whole piece before cache install.
     * Returns null (caller falls back to the whole-piece fetch) when streaming cannot
     * open or the blob is not a seekable Scheme 2 FEE blob. The returned preparation
     * borrows the record's [StreamingSession]; DataSource closes never stop the transfer.
     */
    private suspend fun trySeekableStreaming(
        ctx: StageContext,
        request: StageRequest,
        contentKey: ByteArray?,
    ): StreamingPreparation? {
        val piece = runCatching { havenCache.openSeekablePiece(ctx.piece) }.getOrNull() ?: return null
        publish(ctx.recordKey, StageState.Working(StageStep.FETCHING, totalBytes = ctx.totalBytes))
        val source = ProgressiveCarFeeRangeSource(piece)
        return try {
            sessionPreparation(ctx, request, contentKey, source, pieceSource = piece)
        } catch (e: CancellationException) {
            runCatching { source.close() }
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).i(
                "seekable streaming unavailable for %s, fetching whole piece instead: %s",
                ctx.recordKey,
                e.message,
            )
            runCatching { source.close() }
            null
        }
    }

    /** Drops the remembered file for [recordKey]; used when its download is removed. */
    fun forget(recordKey: String) {
        ready.remove(recordKey)
        streamingSessions.remove(recordKey)?.let { runCatching { it.close() } }
        clearFailure(recordKey)
    }

    /** Drops everything remembered. Called when the identity leaves. */
    fun forgetAll() {
        synchronized(tasks) {
            tasks.values.forEach { it.job.cancel() }
            tasks.clear()
        }
        ready.clear()
        streamingSessions.values.forEach { runCatching { it.close() } }
        streamingSessions.clear()
        consents.clear()
        recentFailures.clear()
        _states.value = emptyMap()
    }

    // ── Workflow Runner ─────────────────────────────────────────────────────────────────────

    private fun fastPath(request: StageRequest): File? {
        val hit = ready[request.recordKey] ?: return null
        val wallet = walletSession.address.value?.lowercase()
        if (hit.wallet != wallet || !hit.file.isFile || hit.file.length() == 0L) {
            ready.remove(request.recordKey, hit)
            return null
        }
        if (request.expectedPieceCid != null && request.expectedPieceCid != hit.pieceCid) {
            throw StagingException(request.recordKey, StagingException.SONG_CHANGED)
        }
        return hit.file
    }

    private suspend fun executeWorkflow(request: StageRequest): File {
        val key = request.recordKey
        try {
            val ctx = resolveContext(request)

            // Stage 0: Already materialized as playable plaintext on disk?
            findPlayableArtifact(ctx.piece.pieceCid)?.let { existing ->
                val file = indexAndEmitStage(ctx, existing, newlyFetched = false)
                _states.update { it - key }
                return file
            }

            // Stage 1: Ensure decryption key is acquired (if encrypted).
            // Runs BEFORE network piece fetch so a signature refusal or canister error fails
            // immediately without wasting bandwidth, while reusing any already-cached key.
            val contentKey = if (ctx.media.isEncrypted) ensureKeyStage(ctx) else null

            // Stage 2: Ensure the raw CAR piece is in HavenCache.
            // Independent of decryption: once fetched, the raw bytes stay cached on disk even
            // if a later stage is cancelled or fails.
            val pieceFetchedFromNetwork = ensurePieceCachedStage(ctx)

            // Stage 3: Materialize playable plaintext from the cached piece into either
            // UnlockedStore ("Keep unlocked content" on) or PlaintextSpool (off).
            val playableFile = materializePlayableStage(ctx, contentKey)

            // Stage 4: Extract chapters & artwork, update residency, and emit Staged.
            val finished = indexAndEmitStage(ctx, playableFile, newlyFetched = pieceFetchedFromNetwork || havenCache.storesUnlocked())
            _states.update { it - key }
            return finished
        } catch (e: CancellationException) {
            _states.update { states -> if (states[key] is StageState.Working) states - key else states }
            throw e
        } catch (e: Throwable) {
            val failure = e.toStagingException(key)
            if (failure.code == StagingException.SIGNATURE_REQUIRED) {
                val daoKey = libraryRepository.state.value.item(key)?.daoKey
                _states.update { it + (key to StageState.NeedsSignature(daoKey)) }
            } else {
                Timber.tag(TAG).w(e, "staging failed id=%s code=%s", key, failure.code)
                recentFailures[key] = RecentFailure(failure, System.currentTimeMillis())
                _states.update { it + (key to StageState.Failed(failure.userMessage)) }
            }
            throw failure
        }
    }

    // ── Stage 0: Context & Playable Artifact Lookup ─────────────────────────────────────────

    private suspend fun resolveContext(request: StageRequest): StageContext {
        val key = request.recordKey
        val wallet = walletSession.address.value
            ?: throw StagingException(key, "WALLET_NOT_CONNECTED")
        val media = awaitMedia(key)
            ?: throw StagingException(key, StagingException.RECORD_GONE)
        val piece = media.pieceRef
            ?: throw StagingException(key, "NO_PIECE_REF")
        if (request.expectedPieceCid != null && request.expectedPieceCid != piece.pieceCid) {
            throw StagingException(key, StagingException.SONG_CHANGED)
        }
        return StageContext(recordKey = key, wallet = wallet, media = media, piece = piece)
    }

    /** Checks durable [UnlockedStore] (when enabled) and session [PlaintextSpool] for a ready file. */
    private suspend fun findPlayableArtifact(pieceCid: String): File? {
        if (havenCache.storesUnlocked()) {
            unlockedStore.find(pieceCid)?.let { return it }
        }
        return plaintextSpool.find(pieceCid)
    }

    /** The record as mirrored. Waits briefly for the mirror when the process has only just started. */
    private suspend fun awaitMedia(recordKey: String): MediaItem? {
        libraryRepository.mediaItem(recordKey)?.let { return it }
        if (libraryRepository.state.value.ready) return null
        val state = withTimeoutOrNull(LIBRARY_WAIT_MS) { libraryRepository.state.first { it.ready } }
        return state?.item(recordKey)?.media
    }

    /** Playable copy or key already held locally: any of them means opening needs no signature. */
    private suspend fun hasLocalPlayableOrKey(media: MediaItem, wallet: String): Boolean {
        val cid = media.pieceRef?.pieceCid ?: return false
        if (findPlayableArtifact(cid) != null) return true
        return havenAol.hasSessionKey(media, aesKeyCache, wallet)
    }

    // ── Stage 1: Gate Verification & Key Acquisition ────────────────────────────────────────

    private suspend fun ensureKeyStage(ctx: StageContext): ByteArray {
        val cacheKey = walletPieceKey(ctx.wallet, ctx.piece.pieceCid)
        aesKeyCache.getSuspend(cacheKey)?.let { return it }

        // Fast path when HavenAol holds an epoch key in its own store (no wallet signature needed).
        if (havenAol.hasCachedKey(ctx.media)) {
            publish(ctx.recordKey, StageState.Working(StageStep.CHECKING_ACCESS))
            return requestKeyFromService(ctx, cacheKey)
        }

        // No key is cached locally: verify membership, market-cap precheck, provider availability,
        // and explicit user signature consent before touching the wallet.
        if (libraryRepository.state.value.item(ctx.recordKey)?.access == AccessState.NOT_MEMBER) {
            throw StagingException(ctx.recordKey, StagingException.NOT_A_MEMBER)
        }

        publish(ctx.recordKey, StageState.Working(StageStep.CHECKING_ACCESS))
        (havenAol.precheck(ctx.media) as? HavenError.MarketCapNotReached)?.let {
            libraryRepository.markNotOpenYet(ctx.recordKey)
            throw StagingException(ctx.recordKey, StagingException.NOT_OPEN_YET, null, it)
        }

        // Skip network availability probe if the raw piece was already downloaded to HavenCache!
        if (!havenCache.exists(ctx.piece.pieceCid)) {
            val verdict = gateKeyAcquisition(
                items = listOf(ctx.media),
                isKeyCached = { false },
                isAvailable = havenCache::isAvailable,
            ).single().second
            if (verdict == KeyGateVerdict.UNAVAILABLE) {
                throw StagingException(ctx.recordKey, StagingException.PIECE_UNAVAILABLE)
            }
        }

        if (!consents.remove(ctx.recordKey)) {
            throw StagingException(ctx.recordKey, StagingException.SIGNATURE_REQUIRED)
        }

        publish(ctx.recordKey, StageState.Working(StageStep.WAITING_FOR_WALLET))
        return requestKeyFromService(ctx, cacheKey)
    }

    private suspend fun requestKeyFromService(ctx: StageContext, cacheKey: String): ByteArray {
        val contentKey = havenAol.decrypt(ctx.media, walletSession).getOrElse { error ->
            if (error is HavenError.MarketCapNotReached) libraryRepository.markNotOpenYet(ctx.recordKey)
            throw error.toStagingException(ctx.recordKey, "CANISTER_CALL_FAILED")
        }
        aesKeyCache.putSuspend(cacheKey, contentKey)
        libraryRepository.clearNotOpenYet(ctx.recordKey)
        return contentKey
    }

    // ── Stage 2: Raw Piece Fetch (Idempotent) ───────────────────────────────────────────────

    /**
     * Ensures the raw piece is installed in [HavenCache]. Returns true if fetched from the
     * network on this run, or false if it was already cached on disk.
     */
    private suspend fun ensurePieceCachedStage(ctx: StageContext): Boolean {
        if (havenCache.exists(ctx.piece.pieceCid)) return false
        // foc-cache emits nothing until the whole piece lands on disk, so this stage shows an
        // indeterminate indicator with total size rather than a fake percentage.
        publish(ctx.recordKey, StageState.Working(StageStep.FETCHING, totalBytes = ctx.totalBytes))
        havenCache.fetch(ctx.piece).getOrElse { error ->
            throw error.toStagingException(ctx.recordKey, "NETWORK_ERROR")
        }
        return true
    }

    // ── Stage 3: Materialize Playable File (CAR Strip + Optional Decrypt) ───────────────────

    private suspend fun materializePlayableStage(ctx: StageContext, contentKey: ByteArray?): File {
        val keepUnlocked = havenCache.storesUnlocked()
        val cid = ctx.piece.pieceCid

        // Re-check in case a concurrent caller materialized it while we waited.
        if (keepUnlocked) {
            unlockedStore.find(cid)?.let { return it }
        } else {
            plaintextSpool.find(cid)?.let { return it }
        }

        var carReceived = 0L
        var carEmitted = 0L
        val payload = havenCache.stream(ctx.piece).stripCarContainer { received, emitted ->
            carReceived = received
            carEmitted = emitted
        }
        val step = if (contentKey != null) StageStep.UNLOCKING else StageStep.PREPARING
        val plaintext: Flow<ByteArray> = if (contentKey != null) {
            havenCipher.decryptStream(contentKey, payload, null)
        } else {
            payload
        }

        val progress = ProgressGate()
        val onProgress: (Long) -> Unit = { written ->
            if (progress.shouldReport(written)) {
                publish(ctx.recordKey, StageState.Working(step, written, ctx.totalBytes))
            }
        }

        val writeResult = if (keepUnlocked) {
            unlockedStore.write(cid, plaintext, onProgress)
        } else {
            plaintextSpool.write(cid, plaintext, onProgress)
        }

        return writeResult.getOrElse { error ->
            if (contentKey != null) {
                Timber.tag(TAG).w(
                    "decrypt diag id=%s pieceCid=%s carRecv=%d carEmit=%d",
                    ctx.recordKey,
                    cid,
                    carReceived,
                    carEmitted,
                )
                throw withDecryptDiag(
                    error.toStagingException(ctx.recordKey, "PLAYBACK_DECRYPT_FAILED"),
                    ctx.recordKey,
                    cid,
                    carReceived,
                    carEmitted,
                )
            }
            throw error.toStagingException(ctx.recordKey, "CACHE_WRITE_FAILED")
        }
    }

    /** Appends non-secret unlock + piece/CAR context to `PLAYBACK_DECRYPT_FAILED` so it surfaces in the UI. */
    private fun withDecryptDiag(
        base: StagingException,
        recordKey: String,
        pieceCid: String,
        carReceived: Long,
        carEmitted: Long,
    ): StagingException {
        if (base.code != "PLAYBACK_DECRYPT_FAILED") return base
        val unlock = havenAol.lastUnlockDiag(recordKey)
        val suffix = buildString {
            append("[piece=").append(pieceCid.take(16)).append(" car=").append(carReceived).append('/').append(carEmitted).append(']')
            if (!unlock.isNullOrBlank()) append(" [").append(unlock).append(']')
        }
        val detail = listOfNotNull(base.detail?.takeIf { it.isNotBlank() }, suffix).joinToString(" ")
        return StagingException(base.recordKey, base.code, detail, base.cause)
    }

    // ── Stage 4: Metadata Indexing & Completion ─────────────────────────────────────────────

    private suspend fun indexAndEmitStage(ctx: StageContext, file: File, newlyFetched: Boolean): File {
        val media = ctx.media
        val chapters = if (media.kind == MediaKind.AUDIO) {
            runCatching { resolveChapters(media, file) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        if (media.kind == MediaKind.AUDIO || media.kind == MediaKind.VIDEO) {
            runCatching { artwork.extract(media.id, file, isVideo = media.kind == MediaKind.VIDEO) }
        }
        if (newlyFetched) runCatching { mediaRepository.noteAccessed(media.id) }
        ready[media.id] = Ready(ctx.wallet.lowercase(), ctx.piece.pieceCid, file)
        recentFailures.remove(media.id)
        _staged.tryEmit(Staged(media.id, ctx.piece.pieceCid, chapters, media.durationSeconds?.let { it * 1000 }))
        return file
    }

    /** Cached chapters while the piece is the same piece, else read the tag and write through. */
    private suspend fun resolveChapters(media: MediaItem, file: File): List<AudioChapter> {
        mediaRepository.cachedChapters(media, file.length())?.let { cached ->
            return cached.map { AudioChapter(it.startMs, it.title) }
        }
        val parsed = withContext(Dispatchers.IO) { readId3Chapters(file) }
        mediaRepository.cacheChapters(media, file.length(), parsed.map { CachedChapter(it.startMs, it.title) })
        return parsed
    }

    private fun publish(recordKey: String, state: StageState) {
        _states.update { it + (recordKey to state) }
    }

    /** Lets a byte counter through about once per megabyte, so progress is not a state write per chunk. */
    private class ProgressGate {
        private var last = -REPORT_EVERY_BYTES

        fun shouldReport(written: Long): Boolean {
            if (written - last < REPORT_EVERY_BYTES) return false
            last = written
            return true
        }
    }

    private companion object {
        const val TAG = "Staging"
        const val LIBRARY_WAIT_MS = 15_000L
        const val FAILURE_MEMO_MS = 8_000L
        const val REPORT_EVERY_BYTES = 1L shl 20
        const val FEE_TAG_ENCRYPT = 96L
    }
}
