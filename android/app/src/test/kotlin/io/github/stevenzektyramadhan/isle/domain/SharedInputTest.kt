package io.github.stevenzektyramadhan.isle.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedInputTest {
    @Test fun coldStartDeliversOnlyOnceAcrossRecreation() {
        assertEquals("https://youtu.be/abc", SharedInput.coldStart("android.intent.action.SEND", "text/plain", "https://youtu.be/abc", false))
        assertNull(SharedInput.coldStart("android.intent.action.SEND", "text/plain", "https://youtu.be/abc", true))
        assertNull(SharedInput.coldStart("android.intent.action.VIEW", "text/plain", "https://youtu.be/abc", false))
        assertEquals("https://youtu.be/abc", SharedInput.warmDelivery("android.intent.action.SEND", "text/plain", "https://youtu.be/abc"))
        assertNull(SharedInput.warmDelivery("android.intent.action.SEND", "text/html", "https://youtu.be/abc"))
    }

    @Test fun warmDeliveryCanBeConsumedOnce() {
        var pending = SharedInput.warmDelivery("android.intent.action.SEND", "text/plain", "https://youtu.be/abc")
        val firstDelivery = pending
        pending = null
        assertEquals("https://youtu.be/abc", firstDelivery)
        assertNull(pending)
    }

    @Test fun extractsSingleHttpOrSpotifyLinkFromSharedText() {
        assertEquals("https://youtu.be/abc", SharedInput.extract("Listen: https://youtu.be/abc"))
        assertEquals("https://open.spotify.com/track/abc", SharedInput.extract("https://open.spotify.com/track/abc."))
        assertEquals("spotify:track:abc", SharedInput.extract("spotify:track:abc"))
    }

    @Test fun rejectsAmbiguousUnsupportedOrNonLinkText() {
        assertNull(SharedInput.extract("https://youtu.be/one https://youtu.be/two"))
        assertNull(SharedInput.extract("https://youtu.be/one spotify:track:two"))
        assertNull(SharedInput.extract("search terms"))
        assertNull(SharedInput.extract("ftp://example.com/audio"))
        assertNull(SharedInput.extract("https://"))
    }
}
