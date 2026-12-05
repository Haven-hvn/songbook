package app.ipfsmedia.core.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.InterruptedIOException

/**
 * Turns `ipfsmedia://item/<record key>` into playable bytes at the moment the player opens it.
 *
 * Media3 calls this on the loading thread of the item being opened, and that thread is allowed
 * to block, so this is where the fetch and the unlock happen. While it blocks, the player
 * reports "buffering" for that item and [MediaStager.states] says what is really going on.
 * Because the player opens the next item a little before the current one ends, the next album
 * is fetched ahead without any code asking for it.
 *
 * Seekable FEE blobs are served by [FeeDataSource], decrypting only the chunks ExoPlayer
 * reads; everything else delegates to a [FileDataSource] over the staged plaintext file.
 *
 * When the player gives up on the item (the user skipped), it interrupts the thread; the wait
 * ends, and the staging run stops if nothing else is waiting on it.
 */
@OptIn(UnstableApi::class)
internal class FeeAwareDataSourceFactory(
    private val stager: MediaStager,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = FeeAwareDataSource(stager)
}

@OptIn(UnstableApi::class)
internal class FeeAwareDataSource(
    private val stager: MediaStager,
) : BaseDataSource(/* isNetwork = */ false) {

    private var inner: DataSource? = null
    private var uri: Uri? = null
    private var session: StreamingSession? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val request = QueueItems.requestOf(dataSpec.uri)
        val delegate: DataSource
        val delegateSpec: DataSpec
        if (request == null) {
            delegate = FileDataSource()
            delegateSpec = dataSpec
        } else {
            val preparation = try {
                runBlocking { stager.prepareStreaming(request) }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("staging interrupted")
            } catch (e: CancellationException) {
                throw InterruptedIOException("staging cancelled")
            }
            when (preparation) {
                is MediaStager.StreamingPreparation.PlayFile -> {
                    delegate = FileDataSource()
                    delegateSpec = dataSpec.withUri(Uri.fromFile(preparation.file))
                }
                is MediaStager.StreamingPreparation.FeeStream -> {
                    // Borrow the shared session: a seek close() must not close its
                    // source, zero its CEK, or stop the underlying foc transfer.
                    val borrowed = preparation.session.also { it.acquire() }
                    session = borrowed
                    delegate = FeeDataSource(
                        source = borrowed.source,
                        key = ByteArray(0),
                        keyIsKek = false,
                        plaintextLength = borrowed.lengthBytes,
                        preloadedEnvelope = borrowed.envelope,
                        preloadedCek = borrowed.cek,
                        ownsSource = false,
                    )
                    delegateSpec = dataSpec
                }
                is MediaStager.StreamingPreparation.PlainStream -> {
                    val borrowed = preparation.session.also { it.acquire() }
                    session = borrowed
                    delegate = RangeSourceDataSource(
                        source = borrowed.source,
                        lengthBytes = borrowed.lengthBytes,
                        ownsSource = false,
                    )
                    delegateSpec = dataSpec
                }
            }
        }
        inner = delegate
        val length = delegate.open(delegateSpec)
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val result = checkNotNull(inner) { "read before open" }.read(buffer, offset, length)
        if (result > 0) bytesTransferred(result)
        return result
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try {
            inner?.close()
        } finally {
            inner = null
            session?.release()
            session = null
            transferEnded()
        }
    }
}

/**
 * Media3 retries a failed load three times by default. A staging failure is an answer, not a
 * glitch: retrying it would repeat a provider probe, or worse a key request, for the same
 * result. Everything else (a read error on a local file) keeps the default behaviour.
 */
@OptIn(UnstableApi::class)
internal class StagingAwareRetryPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (loadErrorInfo.exception.stagingFailure() != null) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
}
