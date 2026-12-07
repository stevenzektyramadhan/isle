package io.github.stevenzektyramadhan.isle.data

import io.github.stevenzektyramadhan.isle.model.TrackItem
import io.github.stevenzektyramadhan.isle.model.effectiveArtworkUrl
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ArtworkLoaderTest {
    private data class FakeImage(val size: Int, val maxDim: Int)

    @Test fun calculatesPowerOfTwoSampleSizeForLargeImages() {
        assertEquals(1, ArtworkLoader.calculateInSampleSize(480, 360, 512))
        assertEquals(2, ArtworkLoader.calculateInSampleSize(1280, 720, 512))
        assertEquals(4, ArtworkLoader.calculateInSampleSize(2560, 1440, 512))
        assertEquals(2, ArtworkLoader.calculateInSampleSize(480, 360, 160))
        assertEquals(8, ArtworkLoader.calculateInSampleSize(1280, 720, 160))
    }

    @Test fun effectiveArtworkPrefersExplicitUrlAndSynthesizesYoutubeThumbnail() {
        val explicit = TrackItem("dQw4w9WgXcQ", "Title", "Artist", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", 200, "https://example.com/art.jpg")
        assertEquals("https://example.com/art.jpg", explicit.effectiveArtworkUrl())

        val yt = TrackItem("dQw4w9WgXcQ", "Title", "Artist", "https://youtu.be/dQw4w9WgXcQ", 200)
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", yt.effectiveArtworkUrl())

        val nonYt = TrackItem("track123456", "Title", "Artist", "https://example.com/track", 200)
        assertNull(nonYt.effectiveArtworkUrl())
    }

    @Test fun deduplicatesConcurrentLoadsAndCachesOnDiskAcrossTargetSizes() = runBlocking {
        val dir = Files.createTempDirectory("artwork-cache-test").toFile()
        try {
            val fetches = AtomicInteger(0)
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val pipeline = ArtworkPipeline<FakeImage>(
                maxMemoryBytes = 1024 * 1024,
                sizeOfEntry = { 100 },
                cacheDirProvider = { dir },
                fetcher = {
                    fetches.incrementAndGet()
                    entered.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                    byteArrayOf(1, 2, 3, 4)
                },
                decoder = { bytes, maxDim -> FakeImage(bytes.size, maxDim) },
            )

            val jobs = List(5) {
                async(Dispatchers.Default) { pipeline.load("https://example.com/cover.jpg", 160) }
            }
            withTimeout(5_000) { entered.await() }
            release.countDown()
            val results = jobs.awaitAll()
            assertEquals(1, fetches.get())
            assertTrue(results.all { it == FakeImage(4, 160) })

            val secondPipeline = ArtworkPipeline<FakeImage>(
                maxMemoryBytes = 1024 * 1024,
                sizeOfEntry = { 100 },
                cacheDirProvider = { dir },
                fetcher = {
                    fetches.incrementAndGet()
                    byteArrayOf(9, 9, 9)
                },
                decoder = { bytes, maxDim -> FakeImage(bytes.size, maxDim) },
            )
            val fromDisk = secondPipeline.load("https://example.com/cover.jpg", 512)
            assertEquals(FakeImage(4, 512), fromDisk)
            assertEquals(1, fetches.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun prunesDiskCacheBeyondMaxFiles() = runBlocking {
        val dir = Files.createTempDirectory("artwork-prune-test").toFile()
        try {
            val pipeline = ArtworkPipeline<FakeImage>(
                maxMemoryBytes = 1024,
                sizeOfEntry = { 100 },
                cacheDirProvider = { dir },
                fetcher = { byteArrayOf(1, 2, 3) },
                decoder = { bytes, maxDim -> FakeImage(bytes.size, maxDim) },
            )
            repeat(ArtworkPipeline.MAX_DISK_FILES + 10) { idx ->
                pipeline.load("https://example.com/$idx.jpg", 160)
            }
            val cachedFiles = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }.orEmpty()
            assertTrue(cachedFiles.size <= ArtworkPipeline.MAX_DISK_FILES)
        } finally {
            dir.deleteRecursively()
        }
    }
}
