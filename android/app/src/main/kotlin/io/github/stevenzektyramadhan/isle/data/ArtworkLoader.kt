package io.github.stevenzektyramadhan.isle.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.stevenzektyramadhan.isle.data.extractor.SharedHttpClient
import io.github.stevenzektyramadhan.isle.data.extractor.UnsafeSpotifyAddress
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

internal class ArtworkPipeline<T : Any>(
    maxMemoryBytes: Int,
    private val sizeOfEntry: (T) -> Int,
    private val cacheDirProvider: () -> File?,
    private val fetcher: (String) -> ByteArray?,
    private val decoder: (ByteArray, Int) -> T?,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<T?>>()
    private val diskLock = Any()
    private val cache = MemoryByteCache(maxMemoryBytes, sizeOfEntry)

    suspend fun load(url: String, maxDimPx: Int): T? {
        val safeMaxDim = maxDimPx.coerceAtLeast(1)
        val key = "$safeMaxDim:$url"
        cache.get(key)?.let { return it }
        val deferred = inFlight.computeIfAbsent(key) {
            scope.async(start = CoroutineStart.LAZY) {
                try {
                    loadUncached(url, safeMaxDim, key)
                } finally {
                    inFlight.remove(key, coroutineContext[Job])
                }
            }
        }
        deferred.start()
        return deferred.await()
    }

    private fun loadUncached(url: String, maxDimPx: Int, cacheKey: String): T? {
        cache.get(cacheKey)?.let { return it }
        return try {
            val bytes = readDisk(url) ?: fetcher(url)?.also { writeDisk(url, it) } ?: return null
            val decoded = decoder(bytes, maxDimPx) ?: return null
            cache.put(cacheKey, decoded)
            decoded
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    private fun readDisk(url: String): ByteArray? {
        val dir = cacheDirProvider() ?: return null
        val file = File(dir, sha256Hex(url))
        if (!file.isFile) return null
        return try {
            val length = file.length()
            if (length <= 0L || length > ArtworkLoader.MAX_BYTES) {
                file.delete()
                return null
            }
            file.setLastModified(System.currentTimeMillis())
            file.readBytes()
        } catch (_: Exception) {
            null
        }
    }

    private fun writeDisk(url: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > ArtworkLoader.MAX_BYTES) return
        val dir = cacheDirProvider() ?: return
        synchronized(diskLock) {
            try {
                if (!dir.exists() && !dir.mkdirs()) return
                val target = File(dir, sha256Hex(url))
                if (target.isFile && target.length() == bytes.size.toLong()) {
                    target.setLastModified(System.currentTimeMillis())
                    return
                }
                val temp = File(dir, "${target.name}.${UUID.randomUUID()}.tmp")
                temp.writeBytes(bytes)
                if (!temp.renameTo(target)) {
                    temp.delete()
                }
                pruneDiskLocked(dir)
            } catch (_: Exception) {
                // Disk cache writes are best-effort.
            }
        }
    }

    private fun pruneDiskLocked(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
        var totalBytes = files.sumOf { it.length() }
        if (files.size <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) return
        val ordered = files.sortedBy { it.lastModified() }
        var remainingCount = ordered.size
        for (candidate in ordered) {
            if (remainingCount <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) break
            val size = candidate.length()
            if (candidate.delete()) {
                remainingCount--
                totalBytes -= size
            }
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MAX_DISK_FILES = 150
        const val MAX_DISK_BYTES = 12L * 1024 * 1024
    }
}

private class MemoryByteCache<T : Any>(
    private val maxBytes: Int,
    private val sizeOfEntry: (T) -> Int,
) {
    private var currentBytes = 0
    private val map = LinkedHashMap<String, T>(16, 0.75f, true)

    @Synchronized
    fun get(key: String): T? = map[key]

    @Synchronized
    fun put(key: String, value: T) {
        val entrySize = sizeOfEntry(value).coerceAtLeast(1)
        val previous = map.put(key, value)
        if (previous != null) {
            currentBytes -= sizeOfEntry(previous).coerceAtLeast(1)
        }
        currentBytes += entrySize
        val iterator = map.entries.iterator()
        while (currentBytes > maxBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            currentBytes -= sizeOfEntry(eldest.value).coerceAtLeast(1)
            iterator.remove()
        }
    }
}

internal object ArtworkLoader {
    internal const val MAX_DIMENSION_PX = 512
    internal const val MAX_BYTES = 2L * 1024 * 1024
    private const val MAX_CACHE_BYTES = 8 * 1024 * 1024

    @Volatile
    private var artworkCacheDir: File? = null

    private val dns = SharedHttpClient.dns
    private val client: OkHttpClient = SharedHttpClient.newBuilder()
        .retryOnConnectionFailure(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val pipeline = ArtworkPipeline<Bitmap>(
        maxMemoryBytes = MAX_CACHE_BYTES,
        sizeOfEntry = { it.allocationByteCount },
        cacheDirProvider = { artworkCacheDir },
        fetcher = ::fetchBytes,
        decoder = ::decodeScaledBitmap,
    )

    fun init(cacheDir: File) {
        artworkCacheDir = File(cacheDir, "artwork")
    }

    suspend fun load(url: String, maxDimPx: Int = MAX_DIMENSION_PX): Bitmap? =
        pipeline.load(url, maxDimPx)

    private fun decodeScaledBitmap(bytes: ByteArray, maxDimPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDimPx)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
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
