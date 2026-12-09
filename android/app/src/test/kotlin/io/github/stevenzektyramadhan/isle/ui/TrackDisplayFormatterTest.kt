package io.github.stevenzektyramadhan.isle.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackDisplayFormatterTest {
    @Test
    fun stripsCommonVideoAndLyricNoiseTags() {
        assertEquals("Coldplay - Yellow", cleanDisplayTitle("Coldplay - Yellow (Official Video)"))
        assertEquals("Coldplay - Fix You", cleanDisplayTitle("Coldplay - Fix You (Official Music Video)"))
        assertEquals("NIKI - La La Lost You", cleanDisplayTitle("NIKI - La La Lost You ( Studio Session )"))
        assertEquals("Tulus - Hati-Hati di Jalan", cleanDisplayTitle("Tulus - Hati-Hati di Jalan [Lyrics]"))
        assertEquals("Pamungkas - To the Bone", cleanDisplayTitle("Pamungkas - To the Bone (Official Audio)"))
        assertEquals("Lany - Malibu Nights", cleanDisplayTitle("Lany - Malibu Nights [Official Lyric Video]"))
        assertEquals("Hindia - Evaluasi", cleanDisplayTitle("Hindia - Evaluasi | Official Music Video"))
    }

    @Test
    fun stripsStackedTagsAndPreservesMeaningfulSubtitles() {
        assertEquals(
            "Dewa 19 - Kangen (Acoustic) (feat. Virzha)",
            cleanDisplayTitle("Dewa 19 - Kangen (Acoustic) (feat. Virzha) [Official Video] [HD]"),
        )
        assertEquals(
            "Sheila On 7 - Dan",
            cleanDisplayTitle("Sheila On 7 - Dan (Remastered 2023) [4K] - "),
        )
    }

    @Test
    fun fallsBackWhenTitleContainsOnlyNoise() {
        assertEquals("(Official Video)", cleanDisplayTitle(" (Official Video) "))
        assertEquals("", cleanDisplayTitle("   "))
    }

    @Test
    fun cleansArtistChannelArtifacts() {
        assertNull(cleanDisplayArtist(null))
        assertNull(cleanDisplayArtist("   "))
        assertEquals("Coldplay", cleanDisplayArtist("Coldplay - Topic"))
        assertEquals("belagu", cleanDisplayArtist("@belagu"))
        assertEquals("Hindia", cleanDisplayArtist("Hindia"))
    }
}
