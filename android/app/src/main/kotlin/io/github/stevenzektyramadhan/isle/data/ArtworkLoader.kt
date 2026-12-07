package io.github.stevenzektyramadhan.isle.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import io.github.stevenzektyramadhan.isle.data.extractor.SpotifyDns
import io.github.stevenzektyramadhan.isle.data.extractor.UnsafeSpotifyAddress
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

internal object ArtworkLoader {
    private const val MAX_DIMENSION_PX = 512
    private const val MAX_BYTES = 2L * 1024 * 1024
    private const val MAX_CACHE_BYTES = 8 * 1024 * 1024

    private val dns = SpotifyDns()
    private val client = OkHttpClient.Builder()
        .dns(dns)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    suspend fun load(url: String): Bitmap? {
        cache.get(url)?.let { return it }
        return withContext(Dispatchers.IO) {
            cache.get(url)?.let { return@withContext it }
            try {
                val bytes = fetchBytes(url) ?: return@withContext null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_DIMENSION_PX)
                }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@withContext null
                cache.put(url, bitmap)
                bitmap
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun fetchBytes(rawUrl: String): ByteArray? {
        var url = rawUrl.toHttpUrlOrNull() ?: return null
        if (url.scheme != "https" && url.scheme != "http") return null
        repeat(6) { hop ->
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            val host = url.host.lowercase().trimEnd('.')
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
                return null
            }
            if (host.contains(':') || host.all { it.isDigit() || it == '.' }) {
                try {
                    dns.lookup(host)
                } catch (_: UnsafeSpotifyAddress) {
                    return null
                }
            }
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    if (hop >= 5) return null
                    val next = response.header("Location")?.let(url::resolve) ?: return null
                    if (next.scheme != "https" && next.scheme != "http") return null
                    if (url.scheme == "https" && next.scheme != "https") return null
                    url = next
                } else {
                    if (response.code !in 200..299) return null
                    val source = response.body.source()
                    val buffer = Buffer()
                    while (buffer.size <= MAX_BYTES) {
                        if (source.read(buffer, minOf(8192L, MAX_BYTES + 1 - buffer.size)) == -1L) break
                    }
                    if (buffer.size > MAX_BYTES) return null
                    return buffer.readByteArray()
                }
            }
        }
        return null
    }

    internal fun calculateInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        if (width <= 0 || height <= 0 || maxDim <= 0) return 1
        var sample = 1
        while (width / (sample * 2) >= maxDim || height / (sample * 2) >= maxDim) {
            sample *= 2
        }
        return sample
    }
}
