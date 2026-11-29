package com.evanna.player.webmusic

import org.junit.Assert.*
import org.junit.Test

class JoshWoodwardMusicSearchTest {
    @Test fun findsTheNearestTitlesInThePublishersSitemap() {
        val home = "https://www.joshwoodward.com"
        val xml = """
            <urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
              <url><loc>$home/song/MoreCrazyGlue</loc></url>
              <url><loc>$home/song/CrazyGlue</loc></url>
              <url><loc>$home/song/CrazyGlue</loc></url>
              <url><loc>https://other.example/song/CrazyGlue</loc></url>
              <url><loc>$home/song/CrazyGlue?next=1</loc></url>
              <url><loc>$home/album/CrazyGlue</loc></url>
            </urlset>
        """.trimIndent()
        assertEquals(listOf("$home/song/CrazyGlue", "$home/song/MoreCrazyGlue"),
            JoshWoodwardMusicSearch.searchPages(xml, listOf("crazy", "glue")).map { it.toString() })
    }

    @Test fun acceptsOnlyPublisherMp3LinksAndTheTrackLicense() {
        val file = "https://www.joshwoodward.com/mp3/TheWake/JoshWoodward-TheWake-04-CrazyGlue.mp3"
        assertEquals(file, JoshWoodwardMusicSearch.audioUrl(file).toString())
        listOf("http://www.joshwoodward.com/mp3/JoshWoodward-Wade.mp3",
            "https://other.example/mp3/JoshWoodward-Wade.mp3",
            "https://www.joshwoodward.com:8443/mp3/JoshWoodward-Wade.mp3",
            "https://www.joshwoodward.com/mp3/JoshWoodward-Wade.mp3?token=123",
            "https://www.joshwoodward.com/mp3/JoshWoodward-Wade%2fother.mp3",
            "https://www.joshwoodward.com/flac/uploads/JoshWoodward-Wade.flac").forEach {
            assertNull(it, JoshWoodwardMusicSearch.audioUrl(it))
        }
        assertTrue(JoshWoodwardMusicSearch.allowsDownload("https://creativecommons.org/licenses/by/4.0/"))
        assertFalse(JoshWoodwardMusicSearch.allowsDownload(null))
        assertFalse(JoshWoodwardMusicSearch.allowsDownload("https://creativecommons.org/licenses/by-nc/4.0/"))
    }
}
