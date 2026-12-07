package io.github.stevenzektyramadhan.isle.data.extractor

import io.github.stevenzektyramadhan.isle.model.AudioQuality
import org.junit.Assert.*
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod

class NewPipeResolverTest {
    private fun stream(id: String, bitrate: Int, format: MediaFormat): AudioStream =
        AudioStream.Builder()
            .setId(id)
            .setContent("https://example.com/$id", true)
            .setDeliveryMethod(DeliveryMethod.PROGRESSIVE_HTTP)
            .setMediaFormat(format)
            .setAverageBitrate(bitrate)
            .build()

    @Test fun highQualityPrefersHighestM4aOrMp3Bitrate() {
        val streams = listOf(
            stream("low-opus", 52, MediaFormat.WEBMA_OPUS),
            stream("high-opus", 160, MediaFormat.WEBMA_OPUS),
            stream("m4a-128", 128, MediaFormat.M4A),
            stream("m4a-48", 48, MediaFormat.M4A),
        )
        assertEquals("m4a-128", NewPipeResolver.selectAudioStream(streams, AudioQuality.HIGH)?.id)
    }

    @Test fun dataSaverPrefersCompactStreamWithinTargetRangeAndFallsBackToLowestPositive() {
        val streams = listOf(
            stream("low-opus", 52, MediaFormat.WEBMA_OPUS),
            stream("mid-opus", 68, MediaFormat.WEBMA_OPUS),
            stream("m4a-128", 128, MediaFormat.M4A),
        )
        assertEquals("mid-opus", NewPipeResolver.selectAudioStream(streams, AudioQuality.DATA_SAVER)?.id)

        val aboveRangeOnly = listOf(
            stream("m4a-96", 96, MediaFormat.M4A),
            stream("m4a-192", 192, MediaFormat.M4A),
        )
        assertEquals("m4a-96", NewPipeResolver.selectAudioStream(aboveRangeOnly, AudioQuality.DATA_SAVER)?.id)
    }

    @Test fun extractsYoutubeVideoIdFromSupportedUrls() {
        assertEquals("dQw4w9WgXcQ", NewPipeResolver.extractYoutubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", NewPipeResolver.extractYoutubeVideoId("https://youtu.be/dQw4w9WgXcQ?t=10"))
        assertEquals("dQw4w9WgXcQ", NewPipeResolver.extractYoutubeVideoId("https://m.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", NewPipeResolver.extractYoutubeVideoId("https://www.youtube.com/live/dQw4w9WgXcQ"))
        assertNull(NewPipeResolver.extractYoutubeVideoId("https://example.com/watch?v=dQw4w9WgXcQ"))
    }
}
