package io.github.stevenzektyramadhan.isle.data.extractor

import org.junit.Assert.*
import org.junit.Test

class YouTubeSearchTest {
    @Test fun parsesFirstNonLiveVideoFromYtInitialData() {
        val html = """
            <html><script>var ytInitialData = {
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "itemSectionRenderer": {
                            "contents": [
                              {
                                "videoRenderer": {
                                  "videoId": "live123",
                                  "title": {"runs": [{"text": "Lofi Radio Live"}]},
                                  "ownerText": {"runs": [{"text": "Lofi Girl"}]},
                                  "badges": [{"metadataBadgeRenderer": {"style": "BADGE_STYLE_TYPE_LIVE_NOW"}}]
                                }
                              },
                              {
                                "videoRenderer": {
                                  "videoId": "vid456",
                                  "title": {"runs": [{"text": "Midnight Beats"}]},
                                  "ownerText": {"runs": [{"text": "Chill Channel"}]},
                                  "lengthText": {"simpleText": "3:45"}
                                }
                              }
                            ]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            };</script></html>
        """.trimIndent()

        val track = YouTubeSearch.parseFirstVideo(html)
        assertNotNull(track)
        assertEquals("vid456", track?.id)
        assertEquals("Midnight Beats", track?.title)
        assertEquals("Chill Channel", track?.artist)
        assertEquals("https://www.youtube.com/watch?v=vid456", track?.originalUrl)
        assertEquals(225L, track?.durationSecs)
    }

    @Test fun parsesMmSsAndHhMmSsDurations() {
        assertEquals(225L, YouTubeSearch.parseDurationSecs("3:45"))
        assertEquals(3750L, YouTubeSearch.parseDurationSecs("1:02:30"))
        assertNull(YouTubeSearch.parseDurationSecs("LIVE"))
    }

    @Test fun parsesMultipleResultsDeduplicatesAndSelectsMediumThumbnail() {
        val raw = """
            {
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "itemSectionRenderer": {
                            "contents": [
                              {
                                "videoRenderer": {
                                  "videoId": "vid1",
                                  "title": {"runs": [{"text": "First Song"}]},
                                  "ownerText": {"runs": [{"text": "Artist 1"}]},
                                  "lengthText": {"simpleText": "3:10"},
                                  "thumbnail": {
                                    "thumbnails": [
                                      {"url": "https://i.ytimg.com/vi/vid1/default.jpg", "width": 120},
                                      {"url": "https://i.ytimg.com/vi/vid1/hqdefault.jpg", "width": 480}
                                    ]
                                  }
                                }
                              },
                              {
                                "videoRenderer": {
                                  "videoId": "vid1",
                                  "title": {"runs": [{"text": "Duplicate Song"}]},
                                  "ownerText": {"runs": [{"text": "Artist 1"}]},
                                  "lengthText": {"simpleText": "3:10"}
                                }
                              },
                              {
                                "videoRenderer": {
                                  "videoId": "vid2",
                                  "title": {"runs": [{"text": "Second Song"}]},
                                  "ownerText": {"runs": [{"text": "Artist 2"}]},
                                  "lengthText": {"simpleText": "4:05"}
                                }
                              }
                            ]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val results = YouTubeSearch.parseSearchResults(raw, limit = 10)
        assertEquals(2, results.size)
        assertEquals("vid1", results[0].id)
        assertEquals("https://i.ytimg.com/vi/vid1/hqdefault.jpg", results[0].artworkUrl)
        assertEquals("vid2", results[1].id)
        assertNull(results[1].artworkUrl)
    }
}
