package io.github.stevenzektyramadhan.isle.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Splits unbounded HTTP GET requests into bounded Range chunks so progressive media
 * servers (such as googlevideo.com) do not throttle a single long-lived connection.
 */
@UnstableApi
internal class ChunkedHttpDataSource(
    private val upstream: HttpDataSource,
    private val chunkBytes: Long = DEFAULT_CHUNK_BYTES,
    private val maxChunkRetries: Int = DEFAULT_MAX_CHUNK_RETRIES,
    private val retryDelayMs: (Int) -> Long = { attempt -> attempt * 250L },
) : DataSource {

    class Factory(
        private val upstreamFactory: HttpDataSource.Factory,
        private val chunkBytes: Long = DEFAULT_CHUNK_BYTES,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = ChunkedHttpDataSource(upstreamFactory.createDataSource(), chunkBytes)
    }

    private var baseSpec: DataSpec? = null
    private var chunked = false
    private var nextPosition = 0L
    private var chunkRemaining = 0L
    private var totalEnd = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.length != C.LENGTH_UNSET.toLong() || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) {
            chunked = false
            baseSpec = null
            return upstream.open(dataSpec)
        }
        val chunkSpec = dataSpec.buildUpon().setLength(chunkBytes).build()
        val opened = upstream.open(chunkSpec)
        val total = parseContentRangeTotal(upstream.responseHeaders)
        if (upstream.responseCode == 206 && total != null && total > dataSpec.position && opened > 0L) {
            chunked = true
            baseSpec = dataSpec
            nextPosition = dataSpec.position
            chunkRemaining = opened
            totalEnd = total
            return total - dataSpec.position
        }
        chunked = false
        baseSpec = null
        upstream.close()
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!chunked) return upstream.read(buffer, offset, length)
        var chunkRetries = 0
        while (true) {
            try {
                if (chunkRemaining <= 0L) {
                    if (nextPosition >= totalEnd) return C.RESULT_END_OF_INPUT
                    upstream.close()
                    val nextSize = minOf(chunkBytes, totalEnd - nextPosition)
                    val nextSpec = baseSpec!!.buildUpon().setPosition(nextPosition).setLength(nextSize).build()
                    val opened = upstream.open(nextSpec)
                    if (upstream.responseCode != 206 || parseContentRangeTotal(upstream.responseHeaders) != totalEnd || opened !in 1L..nextSize) {
                        upstream.close()
                        throw IOException("Invalid chunk response")
                    }
                    chunkRemaining = opened
                }
                val toRead = minOf(length.toLong(), chunkRemaining).toInt()
                val read = upstream.read(buffer, offset, toRead)
                if (read == C.RESULT_END_OF_INPUT) throw IOException("Truncated chunk response")
                nextPosition += read
                chunkRemaining -= read
                return read
            } catch (error: IOException) {
                upstream.close()
                chunkRemaining = 0L
                if (!isRetryableChunkFailure(error) || chunkRetries >= maxChunkRetries) throw error
                chunkRetries++
                val delayMs = retryDelayMs(chunkRetries)
                if (delayMs > 0L) {
                    try {
                        Thread.sleep(delayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw error
                    }
                }
            }
        }
    }

    private fun isRetryableChunkFailure(error: IOException): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        if (error.message == "Invalid chunk response") return false
        for (cause in generateSequence<Throwable>(error) { it.cause }) {
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                return cause.responseCode == 408 || cause.responseCode == 429 || cause.responseCode >= 500
            }
            if (cause is io.github.stevenzektyramadhan.isle.data.extractor.UnsafeSpotifyAddress) {
                return false
            }
        }
        return true
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        chunked = false
        baseSpec = null
        upstream.close()
    }

    private fun parseContentRangeTotal(headers: Map<String, List<String>>): Long? {
        val header = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.singleOrNull() ?: return null
        val slash = header.lastIndexOf('/')
        if (slash == -1) return null
        return header.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0L }
    }

    companion object {
        const val DEFAULT_CHUNK_BYTES = 512L * 1024L
        const val DEFAULT_MAX_CHUNK_RETRIES = 2
    }
}
