package io.github.stevenzektyramadhan.isle.data

import io.github.stevenzektyramadhan.isle.model.TrackItem
import io.github.stevenzektyramadhan.isle.model.effectiveArtworkUrl
import org.junit.Assert.*
import org.junit.Test

class ArtworkLoaderTest {
    @Test fun calculatesPowerOfTwoSampleSizeForLargeImages() {
        assertEquals(1, ArtworkLoader.calculateInSampleSize(480, 360, 512))
        assertEquals(2, ArtworkLoader.calculateInSampleSize(1280, 720, 512))
        assertEquals(4, ArtworkLoader.calculateInSampleSize(2560, 1440, 512))
    }

    @Test fun effectiveArtworkPrefersExplicitUrlAndSynthesizesYoutubeThumbnail() {
        val explicit = TrackItem("dQw4w9WgXcQ", "Title", "Artist", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", 200, "https://example.com/art.jpg")
        assertEquals("https://example.com/art.jpg", explicit.effectiveArtworkUrl())

        val yt = TrackItem("dQw4w9WgXcQ", "Title", "Artist", "https://youtu.be/dQw4w9WgXcQ", 200)
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", yt.effectiveArtworkUrl())

        val nonYt = TrackItem("track123456", "Title", "Artist", "https://example.com/track", 200)
        assertNull(nonYt.effectiveArtworkUrl())
    }
}
