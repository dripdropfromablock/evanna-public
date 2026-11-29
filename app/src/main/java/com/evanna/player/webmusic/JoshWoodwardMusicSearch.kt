package com.evanna.player.webmusic

import com.evanna.player.network.CancelScope
import com.evanna.player.network.HttpAccess
import com.evanna.player.network.NetworkPolicy
import com.evanna.player.network.StreamResponse
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.IOException
import java.util.Locale

internal object JoshWoodwardMusicSearch : MusicSearchProvider {
    override val id = "joshwoodward"
    override val label = "Josh Woodward"
    private val home = "https://www.joshwoodward.com/".toHttpUrl()
    private val access = HttpAccess(NetworkPolicy(home.toString(), requirePublic = true))
    private val songPath = Regex("/song/[A-Za-z0-9_-]{1,120}")
    private val mp3Path = Regex("/mp3/(?:[A-Za-z0-9_-]+/){0,2}JoshWoodward-[A-Za-z0-9_.-]+\\.mp3")
    private val license = "https://creativecommons.org/licenses/by/4.0/"

    override fun search(query: String, cancel: CancelScope): SourceMatches {
        val terms = normalizedTag(query).orEmpty().split(' ').filter(String::isNotBlank)
        if (query.length < 3 || terms.isEmpty()) return SourceMatches()
        val index = home.newBuilder().addPathSegment("sitemap.xml").build()
        val songs = searchPages(fetch(index, cancel, "application/xml", 256 * 1024), terms)
        return SourceMatches(tracks = songs.mapNotNull { page ->
            cancel.checkActive()
            parseTrack(page, fetch(page, cancel, "text/html", 512 * 1024))
        })
    }

    override fun artist(artist: SearchArtist, cancel: CancelScope) = SourceMatches()
    override fun tracks(release: SearchRelease, cancel: CancelScope) = emptyList<SearchTrack>()

    internal fun searchPages(xml: String, terms: List<String>): List<HttpUrl> {
        val joined = terms.joinToString("")
        return Jsoup.parse(xml, "", Parser.xmlParser()).select("url > loc").asSequence()
            .mapNotNull { songUrl(it.text()) }.distinct()
            .filter { page -> terms.all { it in searchKey(page) } }
            .sortedBy { page -> when {
                searchKey(page) == joined -> 0
                searchKey(page).startsWith(joined) -> 1
                else -> 2
            } }.take(5).toList()
    }

    private fun searchKey(page: HttpUrl) = page.pathSegments.last().lowercase(Locale.ROOT)
        .replace("-", "").replace("_", "")

    private fun parseTrack(page: HttpUrl, html: String): SearchTrack? {
        val document = Jsoup.parse(html)
        val recording = document.select("script[type=application/ld+json]").firstNotNullOfOrNull { script ->
            try {
                JSONObject(script.data()).takeIf {
                    it.providerText("@type") == "MusicRecording" && it.providerText("url")?.let(::songUrl) == page
                }
            } catch (_: JSONException) { null }
        } ?: return null
        if (!allowsDownload(recording.providerText("license"))) return null
        val artist = recording.optJSONObject("byArtist")?.providerText("name") ?: return null
        val title = recording.providerText("name") ?: return null
        val album = recording.optJSONObject("inAlbum")?.providerText("name")
        val audio = document.selectFirst("audio#audioPlayer[src]")?.attr("src")?.let(::audioUrl) ?: return null
        return SearchTrack(id, page.pathSegments.last(), title, artist, album, page.toString(),
            downloads = listOf(SearchDownloadFile.JoshWoodward(audio)), format = "MP3")
    }

    internal fun allowsDownload(value: String?) = value == license

    internal fun audioUrl(value: String): HttpUrl? = publishedUrl(value)?.takeIf { mp3Path.matches(it.encodedPath) }

    private fun songUrl(value: String): HttpUrl? = publishedUrl(value)?.takeIf { songPath.matches(it.encodedPath) }

    private fun publishedUrl(value: String): HttpUrl? = home.resolve(value)?.takeIf {
        it.isHttps && it.host == home.host && it.port == 443 && it.query == null && it.fragment == null &&
            it.encodedUsername.isEmpty() && it.encodedPassword.isEmpty()
    }

    private fun fetch(url: HttpUrl, cancel: CancelScope, mime: String, limit: Int): String {
        val response = access.fetch(url.toString(), limit, headers = mapOf("Accept" to mime), scope = cancel)
        if (response.code != 200 || response.headers["Content-Type"]?.substringBefore(';')?.trim() != mime) {
            throw IOException("Josh Woodward’s site did not return the music listing.")
        }
        return response.bytes.toString(Charsets.UTF_8)
    }

    fun openDownload(url: HttpUrl, cancel: CancelScope): StreamResponse {
        require(audioUrl(url.toString()) == url)
        return access.openStream(url.toString(), emptyMap(), cancel)
    }
}
