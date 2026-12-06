package app.ipfsmedia.core.player

import app.ipfsmedia.core.library.AccessState
import app.ipfsmedia.core.library.AppScope
import app.ipfsmedia.core.library.LibraryRepository
import app.ipfsmedia.core.library.OfflineState
import app.ipfsmedia.core.library.UserMessage
import haven.mobile.core.cache.HavenCache
import haven.mobile.core.cache.PlaintextSpool
import haven.mobile.core.cache.SpoolPins
import haven.mobile.core.cache.UnlockedStore
import haven.mobile.core.cache.mirror.MediaRepository
import haven.mobile.core.domain.MediaKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject
import javax.inject.Singleton

/** Where a requested download stands. A record with nothing in progress is absent from the map. */
sealed interface DownloadState {
    data object Queued : DownloadState
    data object Paused : DownloadState
    /** `foc-cache` reports nothing while it fetches, so there is no fraction to show. */
    data object Running : DownloadState

    /** Unlocking it for offline storage needs a signature the user has not agreed to yet. */
    data object NeedsSignature : DownloadState

    data class Failed(val message: UserMessage) : DownloadState
}

/** What this identity's content takes up on the device. */
data class StorageUse(
    /** Raw pieces cached via `foc-cache`. */
    val cacheUsedBytes: Long,
    /** The room the piece cache may use; what it was sized to when the setting is automatic. */
    val cacheQuotaBytes: Long,
    val cachedItems: Int,
    /** Unlocked copies staged for playback or kept unlocked on the device. */
    val stagedBytes: Long,
)

/**
 * "Download": have an upload on the device before it is wanted (docs/PLAN.md §9).
 *
 * Raw pieces are always fetched into [HavenCache] first without needing a signature, so network
 * bytes are preserved on disk regardless of whether key acquisition later succeeds or fails:
 *  - With "Keep unlocked content on this device" off, fetching the piece is the whole download
 *    (plus opportunistic song-list extraction when no signature is needed).
 *  - With "Keep unlocked content on this device" on, the fetched piece is then run through
 *    [MediaStager] to materialize the durable unlocked copy in [UnlockedStore]. If signing or
 *    the canister fails, retrying skips the download and only retries unlocking.
 */
@Singleton
class Downloads @Inject constructor(
    private val havenCache: HavenCache,
    private val unlockedStore: UnlockedStore,
    private val plaintextSpool: PlaintextSpool,
    private val spoolPins: SpoolPins,
    private val mediaRepository: MediaRepository,
    private val library: LibraryRepository,
    private val stager: MediaStager,
    @AppScope private val scope: CoroutineScope,
) {
    private val _states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = _states

    /** Guarded by itself. */
    private val jobs = HashMap<String, Job>()
    private val pending = ArrayDeque<String>()
    private val permits = Semaphore(MAX_CONCURRENT)
    private val approveFlags = HashMap<String, Boolean>()

    /**
     * Starts downloading [recordKey]; does nothing if it is already running.
     *
     * @param approveSignature the user has read why a signature is needed and agreed to one.
     */
    fun download(recordKey: String, approveSignature: Boolean = false) {
        synchronized(jobs) {
            if (jobs[recordKey]?.isActive == true || recordKey in pending) return
            pending.addLast(recordKey); approveFlags[recordKey] = approveSignature
        }
        _states.update { it + (recordKey to DownloadState.Queued) }
        pump()
    }

    fun downloadAll(recordKeys: Collection<String>) { recordKeys.forEach { download(it) } }

    /** Prepare All: enqueue every key (bounded concurrency, resumable, auto-retry). */
    fun prepareAll(recordKeys: Collection<String>) = downloadAll(recordKeys)

    fun pause(recordKey: String) {
        synchronized(jobs) { pending.remove(recordKey); jobs.remove(recordKey) }?.cancel()
        _states.update { it + (recordKey to DownloadState.Paused) }
    }

    fun resume(recordKey: String) {
        _states.update { it - recordKey }
        download(recordKey, approveFlags[recordKey] ?: false)
    }

    /** Move [recordKey] to the front of the queue (playback priority, gap 10). */
    fun prioritize(recordKey: String) {
        synchronized(jobs) {
            if (pending.remove(recordKey)) pending.addFirst(recordKey)
            else if (jobs[recordKey]?.isActive != true) { pending.addFirst(recordKey) }
        }
        if (_states.value[recordKey] == null) _states.update { it + (recordKey to DownloadState.Queued) }
        pump()
    }

    fun queuedKeys(): List<String> = synchronized(jobs) { pending.toList() }

    private fun pump() {
        while (true) {
            val next = synchronized(jobs) {
                if (jobs.values.count { it.isActive } >= MAX_CONCURRENT) return
                if (pending.isEmpty()) return
                pending.removeFirst()
            }
            val approve = synchronized(jobs) { approveFlags[next] ?: false }
            synchronized(jobs) { jobs[next] = scope.launch { permits.withPermit { runWithRetry(next, approve) } } }
        }
    }

    private suspend fun runWithRetry(recordKey: String, approveSignature: Boolean) {
        var attempt = 0
        while (true) {
            run(recordKey, approveSignature)
            val state = _states.value[recordKey]
            if (state !is DownloadState.Failed || attempt >= MAX_RETRIES) break
            attempt++; _states.update { it + (recordKey to DownloadState.Queued) }
            delay(RETRY_DELAY_MS * attempt)
        }
        synchronized(jobs) { jobs.remove(recordKey) }
        pump()
    }

    /** Removes [recordKey]'s content from the device. What is playing keeps its staged file until it ends. */
    fun remove(recordKey: String) {
        scope.launch {
            synchronized(jobs) { jobs.remove(recordKey) }?.cancel()
            val pieceCid = library.mediaItem(recordKey)?.pieceRef?.pieceCid
            if (pieceCid != null) {
                havenCache.remove(pieceCid)
                if (pieceCid !in spoolPins.snapshot()) {
                    unlockedStore.evict(pieceCid)
                    plaintextSpool.evict(pieceCid)
                }
            }
            stager.forget(recordKey)
            mediaRepository.noteResidencyChanged(recordKey)
            _states.update { it - recordKey }
        }
    }

    /**
     * Takes everything [walletAddress] has on this device off it: downloads, cached pieces and
     * unlocked copies. What is playing keeps its staged file until it ends, so clearing never
     * cuts the music. Every item goes back to "not downloaded", which is then the truth.
     */
    suspend fun clearAll(walletAddress: String) {
        synchronized(jobs) {
            jobs.values.forEach { it.cancel() }
            jobs.clear(); pending.clear()
        }
        val held = library.state.value.items.filter { it.offline != OfflineState.NOT_DOWNLOADED }
        havenCache.clearFor(walletAddress)
        unlockedStore.clearFor(walletAddress)
        plaintextSpool.clearUnpinned()
        stager.forgetAll()
        held.forEach { mediaRepository.noteResidencyChanged(it.id) }
        _states.value = emptyMap()
    }

    /**
     * "Keep unlocked content on this device" was switched. Turning it off deletes the durable
     * unlocked copies at once while keeping raw cached downloads in [HavenCache] intact.
     */
    suspend fun unlockedModeChanged(walletAddress: String, enabled: Boolean) {
        synchronized(jobs) {
            jobs.values.forEach { it.cancel() }
            jobs.clear(); pending.clear()
        }
        val held = library.state.value.items.filter { it.offline != OfflineState.NOT_DOWNLOADED }
        if (!enabled) {
            runCatching { unlockedStore.clearFor(walletAddress) }
            runCatching { havenCache.clearUnlockedFor(walletAddress) }
        }
        stager.forgetAll()
        held.forEach { mediaRepository.noteResidencyChanged(it.id) }
        _states.value = emptyMap()
    }

    /** Drops cached pieces that have outlived the cache's keep-for setting. */
    suspend fun clearExpired(walletAddress: String) {
        val expired = library.state.value.items.filter { it.offline == OfflineState.EXPIRED }
        havenCache.clearExpiredFor(walletAddress)
        expired.forEach { mediaRepository.noteResidencyChanged(it.id) }
    }

    /** How much room this identity's content takes, for Settings. Reads the disk; call off the main thread. */
    suspend fun storageUse(): StorageUse {
        val space = havenCache.space()
        return StorageUse(
            cacheUsedBytes = space.usedBytes,
            cacheQuotaBytes = space.quotaBytes,
            cachedItems = space.itemCount,
            stagedBytes = plaintextSpool.usedBytes() + unlockedStore.usedBytes(),
        )
    }

    /** Clears a failure or a signature request the user has seen. */
    fun dismiss(recordKey: String) {
        _states.update { states -> if (states[recordKey] is DownloadState.Running) states else states - recordKey }
    }

    private suspend fun run(recordKey: String, approveSignature: Boolean) {
        _states.update { it + (recordKey to DownloadState.Running) }
        try {
            val item = library.state.value.item(recordKey)
                ?: throw StagingException(recordKey, StagingException.RECORD_GONE)
            val piece = item.media.pieceRef
                ?: throw StagingException(recordKey, "NO_PIECE_REF")
            when (item.access) {
                AccessState.NOT_MEMBER -> throw StagingException(recordKey, StagingException.NOT_A_MEMBER)
                AccessState.NOT_OPEN_YET -> throw StagingException(recordKey, StagingException.NOT_OPEN_YET)
                AccessState.OPEN, AccessState.MEMBER, AccessState.UNKNOWN -> Unit
            }

            // Stage 1 of Download: Always ensure the raw piece is on disk first (unless an
            // unlocked copy already exists). This costs no signature, and guarantees a failed
            // signature or canister call never forces a second download.
            val alreadyUnlocked = havenCache.storesUnlocked() && unlockedStore.exists(piece.pieceCid)
            if (!alreadyUnlocked && !havenCache.exists(piece.pieceCid)) {
                havenCache.fetch(piece).getOrElse { throw it.toStagingException(recordKey, "NETWORK_ERROR") }
                mediaRepository.noteResidencyChanged(recordKey)
            }

            // Stage 2 of Download: Materialize unlocked copy (when "keep unlocked" is on) or
            // opportunistically index album chapters (when "keep unlocked" is off and no
            // signature is required).
            if (havenCache.storesUnlocked()) {
                if (approveSignature) stager.approveSignature(recordKey)
                stager.stage(StageRequest(recordKey))
            } else if (item.media.kind == MediaKind.AUDIO && !item.songsKnown) {
                if (approveSignature) stager.approveSignature(recordKey)
                if (approveSignature || !stager.needsSignature(recordKey)) {
                    try {
                        stager.stage(StageRequest(recordKey))
                    } catch (e: StagingException) {
                        // The raw download itself succeeded. The songs will show on first play.
                        stager.clearFailure(recordKey)
                    }
                }
            }
            _states.update { it - recordKey }
        } catch (e: CancellationException) {
            _states.update { it - recordKey }
            throw e
        } catch (e: Throwable) {
            val failure = e.toStagingException(recordKey)
            // The stager keeps its own note of this; the download's is the one that is shown.
            stager.clearFailure(recordKey)
            val state = if (failure.code == StagingException.SIGNATURE_REQUIRED) {
                DownloadState.NeedsSignature
            } else {
                DownloadState.Failed(failure.userMessage)
            }
            _states.update { it + (recordKey to state) }
        }
    }

    companion object { const val MAX_CONCURRENT = 2; const val MAX_RETRIES = 2; const val RETRY_DELAY_MS = 2_000L }
}
