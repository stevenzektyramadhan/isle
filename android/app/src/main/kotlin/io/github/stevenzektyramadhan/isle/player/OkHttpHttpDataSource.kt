package io.github.stevenzektyramadhan.isle.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import io.github.stevenzektyramadhan.isle.data.extractor.SharedHttpClient
import io.github.stevenzektyramadhan.isle.data.extractor.SpotifyDns
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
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
    private val dns: SpotifyDns,
    private val userAgent: String?,
    private val defaultRequestProperties: HttpDataSource.RequestProperties?,
) : BaseDataSource(true), HttpDataSource {

    class Factory(
        client: OkHttpClient,
    ) : HttpDataSource.Factory {
        private val dns = SharedHttpClient.dns
        private val hardenedClient = client.newBuilder()
            .dns(dns)
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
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
            OkHttpHttpDataSource(hardenedClient, dns, userAgent, defaultRequestProperties)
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
            var request = builder.build()
            var redirects = 0
            var result: Response
            while (true) {
                val host = request.url.host.lowercase().trimEnd('.')
                if (request.url.username.isNotEmpty() || request.url.password.isNotEmpty() ||
                    host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
                    throw IOException("Unsafe URL host or credentials")
                }
                if (host.contains(':') || host.all { it.isDigit() || it == '.' }) dns.lookup(host)
                result = client.newCall(request).execute()
                if (result.code !in listOf(301, 302, 303, 307, 308)) break
                val next = result.header("Location")?.let(request.url::resolve)
                val code = result.code
                result.close()
                if (++redirects > 10 || next == null || (request.url.isHttps && !next.isHttps)) throw IOException("Invalid redirect")
                val nextBuilder = request.newBuilder().url(next)
                if (request.url.host != next.host || request.url.port != next.port || request.url.scheme != next.scheme) {
                    nextBuilder.removeHeader("Authorization").removeHeader("Cookie").removeHeader("Proxy-Authorization")
                }
                if ((code == 303 && request.method != "HEAD") || (code in listOf(301, 302) && request.method == "POST")) {
                    nextBuilder.method("GET", null)
                }
                request = nextBuilder.build()
            }
            result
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
        val skip = if (executed.code == 200) dataSpec.position else 0L
        var partialLength: Long? = null
        if (executed.code == 206) {
            val match = executed.headers("Content-Range").singleOrNull()?.let { RANGE.matchEntire(it) }
            val start = match?.groupValues?.get(1)?.toLongOrNull()
            val end = match?.groupValues?.get(2)?.toLongOrNull()
            val total = match?.groupValues?.get(3)?.toLongOrNull()
            if (start != dataSpec.position || end == null || total == null || end < start || end >= total ||
                (dataSpec.length != C.LENGTH_UNSET.toLong() && end - start >= dataSpec.length) ||
                (contentLength >= 0 && contentLength != end - start + 1)) {
                closeConnection()
                throw HttpDataSource.HttpDataSourceException("Invalid Content-Range", dataSpec, PlaybackException.ERROR_CODE_IO_UNSPECIFIED, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
            }
            partialLength = end - start + 1
        }
        bytesRemaining = when {
            partialLength != null -> partialLength
            dataSpec.length != C.LENGTH_UNSET.toLong() && contentLength >= 0L -> minOf(dataSpec.length, (contentLength - skip).coerceAtLeast(0))
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            contentLength >= 0L -> (contentLength - skip).coerceAtLeast(0)
            else -> C.LENGTH_UNSET.toLong()
        }
        stream = executed.body.byteStream()
        try {
            var remaining = skip
            val buffer = ByteArray(8192)
            while (remaining > 0) {
                val count = stream!!.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (count == -1) throw IOException("Position beyond end of response")
                remaining -= count
            }
        } catch (error: IOException) {
            closeConnection()
            throw HttpDataSource.HttpDataSourceException.createForIOException(error, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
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
        if (read == -1) {
            if (bytesRemaining != C.LENGTH_UNSET.toLong() && bytesRemaining > 0L) {
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    EOFException("Unexpected end of stream"),
                    activeSpec,
                    HttpDataSource.HttpDataSourceException.TYPE_READ,
                )
            }
            return C.RESULT_END_OF_INPUT
        }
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

    companion object {
        private val RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)
    }
}
