package com.evanna.player.webmusic

import com.evanna.player.network.CancelScope
import com.evanna.player.network.HttpAccess
import com.evanna.player.network.NetworkPolicy
import com.evanna.player.network.StreamResponse
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException

internal object SoundImageMusicSearch : MusicSearchProvider {
    override val id = "soundimage"
    override val label = "SoundImage"
    private const val composer = "Eric Matyas"
    private val home = "https://soundimage.org/".toHttpUrl()
    private val access = HttpAccess(NetworkPolicy(home.toString(), requirePublic = true))
    private val pagePath = Regex("/(?:[a-z0-9-]+/){1,3}")
    private val audioPath = Regex("/wp-content/uploads/[0-9]{4}/(?:0[1-9]|1[0-2])/[A-Za-z0-9._%+-]+\\.mp3")
    private val encodedSeparator = Regex("%(?:00|2f|5c|25)", RegexOption.IGNORE_CASE)

    private data class SearchPages(
        val pending: List<HttpUrl>, val nextIndex: HttpUrl?, val checked: Set<HttpUrl> = emptySet(),
    )

    override fun search(query: String, cancel: CancelScope): SourceMatches = search(query, cancel, ::fetchHtml)

    internal fun search(query: String, cancel: CancelScope, fetch: (HttpUrl, CancelScope) -> String): SourceMatches {
        val words = normalizedTag(query).orEmpty().split(' ').filter { it.isNotBlank() }
        if (query.length < 3 || words.isEmpty()) return SourceMatches()
        val search = home.newBuilder().addQueryParameter("s", query).build()
        return searchBatch(words, SearchPages(emptyList(), search), cancel, fetch)
    }

    private fun searchBatch(
        words: List<String>, cursor: SearchPages, cancel: CancelScope, fetch: (HttpUrl, CancelScope) -> String,
    ): SourceMatches {
        val index = cursor.nextIndex
        val pages = if (cursor.pending.isEmpty() && index != null) {
            val document = Jsoup.parse(fetch(index, cancel))
            val links = document.select("#content article h2.entry-title > a[rel=bookmark][href]").asSequence()
                .mapNotNull { link -> sourceUrl(home, link.attr("href"))?.takeIf { pagePath.matches(it.encodedPath) } }
                .filterNot { it in cursor.checked }.distinct().toList()
            cursor.copy(pending = links, nextIndex = nextIndex(index, document))
        } else cursor
        val batch = pages.pending.take(3)
        val tracks = batch.flatMap { page ->
            cancel.checkActive()
            parseTracks(page, fetch(page, cancel))
                .filter { track -> words.all { it in normalizedTag(track.title).orEmpty() } }
        }.distinctBy { it.id }
        val remaining = pages.copy(pending = pages.pending.drop(batch.size), checked = pages.checked + batch)
        return SourceMatches(tracks = tracks, loadMore = if (remaining.pending.isNotEmpty() || remaining.nextIndex != null) {
            { scope -> searchBatch(words, remaining, scope, fetch) }
        } else null)
    }

    private fun nextIndex(current: HttpUrl, document: Document): HttpUrl? {
        val page = current.pathSegments.getOrNull(1)?.toIntOrNull() ?: 1
        val expected = home.newBuilder().addPathSegments("page/${page + 1}/").build()
        val query = current.queryParameter("s")
        val next = document.select("#content .nav-previous a[href]").asSequence()
            .mapNotNull { current.resolve(it.attr("href")) }.firstOrNull { link ->
                link.querySize == 1 && link.queryParameter("s") == query &&
                    link.newBuilder().query(null).build() == expected
            }
        return next?.let { expected.newBuilder().addQueryParameter("s", query).build() }
    }

    override fun artist(artist: SearchArtist, cancel: CancelScope) = SourceMatches()
    override fun tracks(release: SearchRelease, cancel: CancelScope) = emptyList<SearchTrack>()

    internal fun parseTracks(page: HttpUrl, html: String): List<SearchTrack> =
        Jsoup.parse(html).select("#content article .entry-content p").asSequence()
            .filter { it.ownText().startsWith("Free download", ignoreCase = true) }
            .flatMap { it.select("a[href]").asSequence() }
            .mapNotNull { link ->
                val title = link.text().trim().takeIf { it.length in 1..180 && it.none(Char::isISOControl) }
                    ?: return@mapNotNull null
                val file = audioUrl(page, link.attr("href")) ?: return@mapNotNull null
                SearchTrack(id, file.encodedPath, title, composer, null, page.toString(),
                    downloads = listOf(SearchDownloadFile.SoundImage(file)), format = "MP3")
            }.distinctBy { it.id }.toList()

    internal fun audioUrl(value: String): HttpUrl? = audioUrl(home, value)

    private fun audioUrl(page: HttpUrl, value: String): HttpUrl? = sourceUrl(page, value)?.takeIf {
        audioPath.matches(it.encodedPath) && !encodedSeparator.containsMatchIn(it.encodedPath)
    }

    private fun sourceUrl(page: HttpUrl, value: String): HttpUrl? {
        val url = page.resolve(value) ?: return null
        if (url.host != home.host || url.port != (if (url.isHttps) 443 else 80) ||
            url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty() || url.query != null ||
            url.fragment != null) return null
        // Older pages publish HTTP links for files that the same host serves over HTTPS.
        return url.newBuilder().scheme("https").port(443).build()
    }

    private fun fetchHtml(url: HttpUrl, cancel: CancelScope): String {
        val response = access.fetch(url.toString(), 1024 * 1024, headers = mapOf("Accept" to "text/html"), scope = cancel)
        if (response.code != 200) throw IOException("SoundImage returned HTTP ${response.code}.")
        if (response.headers["Content-Type"]?.substringBefore(';')?.trim()?.equals("text/html", true) != true)
            throw IOException("SoundImage did not return a track page.")
        return response.bytes.toString(Charsets.UTF_8)
    }

    fun openDownload(url: HttpUrl, cancel: CancelScope): StreamResponse {
        require(audioUrl(url.toString()) == url)
        return access.openStream(url.toString(), emptyMap(), cancel)
    }
}
