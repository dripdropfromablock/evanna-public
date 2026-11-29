package com.evanna.player.webmusic

import com.evanna.player.network.CancelScope
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SoundImageMusicSearchTest {
    @Test fun extractsOnlyPublishedDownloadsFromTrackMarkup() {
        val page = "https://soundimage.org/fantasy-6/".toHttpUrl()
        val html = """
            <base href="https://external.example/">
            <div id="content"><article><div class="entry-content">
              <p>Listen: <a href="/wp-content/uploads/2015/08/preview.mp3">Preview</a></p>
              <p>Free downloads &#8211; <a href="http://soundimage.org/wp-content/uploads/2015/08/A%20B.mp3">A &amp; B</a>
                | <a href="//external.example/wp-content/uploads/2015/08/external.mp3">External</a>
                | <a href="/wp-content/uploads/2015/08/loop.ogg">Loop</a>
                | <a href="/wp-content/uploads/2015/08/a%2fb.mp3">Encoded separator</a></p>
              <script>document.write('<p>Free download <a href="/wp-content/uploads/2015/08/script.mp3">Script</a></p>')</script>
            </div></article></div>
        """.trimIndent()
        val result = SoundImageMusicSearch.parseTracks(page, html).single()
        assertEquals("A & B", result.title)
        assertEquals("Eric Matyas", result.artist)
        val file = result.downloads.single() as SearchDownloadFile.SoundImage
        assertEquals("https://soundimage.org/wp-content/uploads/2015/08/A%20B.mp3", file.url.toString())
        assertNull(SoundImageMusicSearch.audioUrl("https://soundimage.org:8443/wp-content/uploads/2015/08/other.mp3"))
    }

    @Test fun loadsThreePagesAtATimeAndRetriesTheSameBatch() {
        val requested = mutableListOf<String>()
        val cancel = CancelScope()
        var failNext = true
        val result = SoundImageMusicSearch.search("game", cancel) { url, _ ->
            requested += url.encodedPath
            when (url.encodedPath) {
                "/" -> index("/one/", "/two/", "/three/", "/four/", next = "/page/2/?s=game")
                "/page/2/" -> index("/four/", "/five/")
                "/four/" -> {
                    if (failNext) throw IOException("Source temporarily unavailable")
                    track("Fourth Game", "four")
                }
                "/one/" -> track("First Game", "one")
                "/five/" -> track("Fifth Game", "five")
                else -> ""
            }
        }
        assertEquals(listOf("/", "/one/", "/two/", "/three/"), requested)
        assertEquals(listOf("First Game"), result.tracks.map { it.title })

        val more = checkNotNull(result.loadMore)
        assertThrows(IOException::class.java) { more(cancel) }
        failNext = false
        val second = more(cancel)
        assertEquals(listOf("Fourth Game"), second.tracks.map { it.title })
        assertEquals(listOf("/", "/one/", "/two/", "/three/", "/four/", "/four/"), requested)

        val last = checkNotNull(second.loadMore)(cancel)
        assertEquals(listOf("/page/2/", "/five/"), requested.takeLast(2))
        assertEquals(listOf("Fifth Game"), last.tracks.map { it.title })
        assertNull(last.loadMore)
    }

    @Test fun ignoresOffSiteDuplicateAndInvalidSearchLinks() {
        val result = SoundImageMusicSearch.search("game", CancelScope()) { url, _ ->
            when (url.encodedPath) {
                "/" -> index("/one/", "https://external.example/two/", "/one/", "/?s=game",
                    next = "/page/2/?s=different")
                "/one/" -> track("First Game", "one")
                else -> error("Unexpected request: $url")
            }
        }
        assertEquals(listOf("First Game"), result.tracks.map { it.title })
        assertNull(result.loadMore)
    }

    private fun index(vararg links: String, next: String? = null): String {
        val results = links.joinToString("") { """<article><h2 class="entry-title"><a href="$it" rel="bookmark">Page</a></h2></article>""" }
        val navigation = next?.let { """<nav><div class="nav-previous"><a href="$it">Older posts</a></div></nav>""" }.orEmpty()
        return """<div id="content">$results$navigation</div>"""
    }

    private fun track(title: String, file: String) = """
        <div id="content"><article><div class="entry-content">
          <p>Free download: <a href="/wp-content/uploads/2024/04/$file.mp3">$title</a></p>
        </div></article></div>
    """.trimIndent()
}
