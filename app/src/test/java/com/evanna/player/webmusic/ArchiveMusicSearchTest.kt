package com.evanna.player.webmusic

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class ArchiveMusicSearchTest {
    @Test fun acceptsDeclaredOpenLicenses() {
        listOf("http://creativecommons.org/publicdomain/zero/1.0/",
            "https://creativecommons.org/publicdomain/mark/1.0/",
            "https://creativecommons.org/licenses/by/4.0/",
            "https://creativecommons.org/licenses/by-sa/3.0").forEach {
            assertTrue(it, ArchiveMusicSearch.allowsDownload(it))
        }
        listOf(null, "https://creativecommons.org/licenses/by-nc/4.0/",
            "https://creativecommons.org/licenses/by-nd/4.0/",
            "https://creativecommons.org.evil.example/licenses/by/4.0/",
            "https://creativecommons.org@evil.example/licenses/by/4.0/").forEach {
            assertFalse(it, ArchiveMusicSearch.allowsDownload(it))
        }
    }

    @Test fun archiveFileKeepsTheRequestedPathAcrossRedirects() {
        val sha1 = "AB".repeat(20)
        val file = checkNotNull(ArchiveAudioFile.parse("example_1", "disc 1/A #1.FLAC", 500, sha1))
        assertEquals("https://archive.org/download/example_1/disc%201/A%20%231.FLAC", file.url.toString())
        assertEquals("flac", file.format)
        assertEquals(sha1.lowercase(), file.sha1)
        assertTrue(file.permits("https://ia800308.us.archive.org/21/items/example_1/disc%201/A%20%231.FLAC".toHttpUrl()))
        listOf("https://archive.org.example.com/download/example_1/disc%201/A%20%231.FLAC",
            "http://ia800308.us.archive.org/21/items/example_1/disc%201/A%20%231.FLAC",
            "https://ia800308.us.archive.org:8443/21/items/example_1/disc%201/A%20%231.FLAC",
            "https://archive.org/download/different/disc%201/A%20%231.FLAC",
            "https://archive.org/download/example_1/disc%201%2fA%20%231.FLAC").forEach {
            assertFalse(it, file.permits(it.toHttpUrl()))
        }
        listOf("../A.flac", "disc 1/../A.flac", "A.wav", "/A.flac", "A\u0000.flac").forEach {
            assertNull(it, ArchiveAudioFile.parse("example_1", it, 500, sha1))
        }
        assertNull(ArchiveAudioFile.parse("example_1", "A.flac", WEB_AUDIO_MAX_BYTES + 1, sha1))
        assertNull(ArchiveAudioFile.parse("example_1", "A.flac", 500, "truncated"))
    }
}
