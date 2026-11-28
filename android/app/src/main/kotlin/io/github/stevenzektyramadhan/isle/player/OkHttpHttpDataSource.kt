package io.github.stevenzektyramadhan.isle.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import java.io.IOException
import java.io.InputStream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Media3 [HttpDataSource] backed by [OkHttpClient] so Happy Eyeballs (`fastFallback`),
 * connection pooling, and [io.github.stevenzektyramadhan.isle.data.extractor.SpotifyDns]
 * apply to media stream requests as well as metadata extraction.
 */
@UnstableApi
internal class OkHttpHttpDataSource private constructor(
    private val client: OkHttpClient,
    private val userAgent: String?,
    private val defaultRequestProperties: HttpDataSource.RequestProperties?,
) : BaseDataSource(true), HttpDataSource {

    class Factory(
        private val client: OkHttpClient,
    ) : HttpDataSource.Factory {
        private val defaultRequestProperties = HttpDataSource.RequestProperties()
        private var userAgent: String? = null

        fun setUserAgent(userAgent: String?): Factory {
            this.userAgent = userAgent
            return this
        }

        override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): HttpDataSource.Factory {
            this.defaultRequestProperties.clearAndSet(defaultRequestProperties)
            return this
        }

        override fun createDataSource(): HttpDataSource =
            OkHttpHttpDataSource(client, userAgent, defaultRequestProperties)
    }

    private val requestProperties = HttpDataSource.RequestProperties()
    private var dataSpec: DataSpec? = null
    private var response: Response? = null
    private var stream: InputStream? = null
    private var opened = false
    private var bytesRemaining = 0L

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun getResponseCode(): Int = response?.code ?: -1

    override fun getResponseHeaders(): Map<String, List<String>> =
        response?.headers?.toMultimap() ?: emptyMap()

    override fun getUri(): Uri? =
        response?.request?.url?.toString()?.let(Uri::parse) ?: dataSpec?.uri

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        transferInitializing(dataSpec)
        val url = dataSpec.uri.toString().toHttpUrlOrNull()
            ?: throw HttpDataSource.HttpDataSourceException(
                "Invalid URL",
                dataSpec,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        val builder = Request.Builder().url(url)
        defaultRequestProperties?.snapshot?.forEach { (k, v) -> builder.header(k, v) }
        requestProperties.snapshot.forEach { (k, v) -> builder.header(k, v) }
        if (!userAgent.isNullOrBlank()) builder.header("User-Agent", userAgent)
        dataSpec.httpRequestHeaders.forEach { (k, v) -> builder.header(k, v) }
        HttpUtil.buildRangeRequestHeader(dataSpec.position, dataSpec.length)?.let {
            builder.header("Range", it)
        }
        val body = dataSpec.httpBody?.toRequestBody()
            ?: if (dataSpec.httpMethod == DataSpec.HTTP_METHOD_POST) ByteArray(0).toRequestBody() else null
        builder.method(dataSpec.httpMethodString, body)

        val executed = try {
            client.newCall(builder.build()).execute()
        } catch (error: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                error,
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }
        response = executed

        if (!executed.isSuccessful) {
            val headers = executed.headers.toMultimap()
            val errorBody = try { executed.body.bytes() } catch (_: IOException) { ByteArray(0) }
            val code = executed.code
            val message = executed.message
            closeConnection()
            throw HttpDataSource.InvalidResponseCodeException(code, message, null, headers, dataSpec, errorBody)
        }

        val contentLength = executed.body.contentLength()
        bytesRemaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            contentLength >= 0L -> contentLength
            else -> C.LENGTH_UNSET.toLong()
        }
        stream = executed.body.byteStream()
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val activeSpec = dataSpec!!
        val toRead = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            minOf(length.toLong(), bytesRemaining).toInt()
        } else {
            length
        }
        val read = try {
            stream!!.read(buffer, offset, toRead)
        } catch (error: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                error,
                activeSpec,
                HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }
        if (read == -1) return C.RESULT_END_OF_INPUT
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= read
        }
        bytesTransferred(read)
        return read
    }

    override fun close() {
        dataSpec = null
        closeConnection()
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun closeConnection() {
        try { stream?.close() } catch (_: IOException) { }
        stream = null
        response?.close()
        response = null
    }
}
