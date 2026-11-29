package com.evanna.player.webmusic

import com.evanna.player.network.CancelScope
import com.evanna.player.network.HttpAccess
import com.evanna.player.network.NetworkPolicy
import com.evanna.player.network.StreamResponse
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

internal object ArchiveMusicSearch : MusicSearchProvider {
    override val id = "archive"
    override val label = "Internet Archive"
    private val root = "https://archive.org/".toHttpUrl()
    private val access = HttpAccess(NetworkPolicy(root.toString(), requirePublic = true))
    private val audioExtensions = setOf("flac", "mp3", "aif", "aiff", "alac", "ape", "aac", "m4a", "ogg", "opus", "shn", "wav", "wma")
    private val licensePath = Regex("/(?:licenses/(?:by|by-sa)/(?:1\\.0|2\\.0|2\\.5|3\\.0|4\\.0)|licenses/publicdomain|publicdomain/(?:zero|mark)/1\\.0)/?")

    override fun search(query: String, cancel: CancelScope): SourceMatches {
        val words = query.trim().split(Regex("\\s+")).filter { it.any(Char::isLetterOrDigit) }
        if (words.isEmpty()) return SourceMatches()
        val expression = words.joinToString(" AND ") {
            val term = literal(it)
            "(title:$term OR creator:$term OR description:$term)"
        }
        val phrase = literal(words.joinToString(" "))
        val exact = if (words.size > 1) find("title:$phrase OR creator:$phrase", cancel) else SourceMatches()
        val hits = exact.takeIf { it.releases.isNotEmpty() } ?: find(expression, cancel)
        return hits.copy(tracks = firstTracks(hits, cancel).filter { track ->
            val text = listOfNotNull(track.title, track.artist, track.album, track.release?.title).joinToString(" ")
            words.all { text.contains(it, ignoreCase = true) }
        })
    }

    override fun artist(artist: SearchArtist, cancel: CancelScope): SourceMatches {
        require(artist.provider == id)
        val hits = find("creator:${literal(artist.id)}", cancel)
        return hits.copy(tracks = firstTracks(hits, cancel))
    }

    private fun firstTracks(hits: SourceMatches, cancel: CancelScope): List<SearchTrack> {
        // Archive indexes releases. Resolve the leading hit to expose recordings without fetching every album as the user types.
        val first = hits.releases.firstOrNull() ?: return emptyList()
        return try { tracks(first, cancel) } catch (_: Exception) {
            cancel.checkActive()
            emptyList()
        }
    }

    private fun find(expression: String, cancel: CancelScope): SourceMatches {
        val uri = root.newBuilder().addPathSegment("advancedsearch.php")
            .addQueryParameter("q", "mediatype:audio AND licenseurl:* AND ($expression)")
            .addQueryParameter("output", "json").addQueryParameter("rows", "36")
        listOf("identifier", "title", "creator", "licenseurl").forEach { uri.addQueryParameter("fl[]", it) }
        val rows = JSONObject(providerGet(uri.build(), cancel, 512 * 1024)).getJSONObject("response").getJSONArray("docs")
        val releases = mutableListOf<SearchRelease>()
        val artists = linkedMapOf<String, SearchArtist>()
        for (i in 0 until minOf(rows.length(), 36)) {
            val row = rows.optJSONObject(i) ?: continue
            if (!allowsDownload(row.providerText("licenseurl"))) continue
            val key = row.providerText("identifier", 100)?.takeIf(archiveIdentifier::matches) ?: continue
            val title = row.providerText("title") ?: continue
            val creators = creators(row)
            releases += SearchRelease(id, key, title, creators.joinToString(", "), itemUrl(key))
            creators.forEach { name ->
                val page = root.newBuilder().addPathSegment("search").addQueryParameter("query", "mediatype:audio AND creator:${literal(name)}").build()
                artists.putIfAbsent(name.lowercase(Locale.ROOT), SearchArtist(id, name, name, page.toString()))
            }
        }
        return SourceMatches(artists.values.toList(), releases.distinctBy { it.id })
    }

    private fun literal(value: String) = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
    private fun itemUrl(key: String) = root.newBuilder().addPathSegment("details").addPathSegment(key).build().toString()

    private fun creators(row: JSONObject): List<String> {
        val values = row.optJSONArray("creator") ?: return listOfNotNull(row.providerText("creator"))
        return (0 until minOf(values.length(), 16)).mapNotNull { (values.opt(it) as? String)?.trim()?.takeIf { name ->
            name.isNotEmpty() && name.length <= 400 && name.none(Char::isISOControl)
        } }
    }

    override fun tracks(release: SearchRelease, cancel: CancelScope): List<SearchTrack> {
        require(release.provider == id && archiveIdentifier.matches(release.id))
        val url = root.newBuilder().addPathSegment("metadata").addPathSegment(release.id).build()
        return albumTracks(release, JSONObject(providerGet(url, cancel, 4 * 1024 * 1024)))
    }

    internal fun albumTracks(release: SearchRelease, item: JSONObject): List<SearchTrack> {
        val metadata = item.getJSONObject("metadata")
        if (metadata.providerText("identifier") != release.id || metadata.providerText("mediatype") != "audio")
            throw IOException("The source could not identify this release.")
        if (!allowsDownload(metadata.providerText("licenseurl")) ||
            item.flag("is_dark") || metadata.flag("access-restricted-item") || metadata.flag("nodownload") ||
            metadata.flag("stream_only") || metadata.flag("stream-only") || metadata.flag("private")) return emptyList()
        val files = item.getJSONArray("files")
        if (files.length() > 6000) throw IOException("This release is too large. Open it at Internet Archive.")
        val groups = linkedMapOf<String, MutableList<JSONObject>>()
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val name = file.providerText("name", 1024) ?: continue
            if (extension(name) !in audioExtensions) continue
            val original = file.providerText("original", 1024)?.takeIf { extension(it) in audioExtensions } ?: name
            groups.getOrPut(original) { mutableListOf() }.add(file)
        }
        return groups.mapNotNull { (original, variants) ->
            val info = variants.find { it.providerText("name", 1024) == original } ?: variants.first()
            val downloads = variants.mapNotNull file@{ row ->
                if (row.flag("private") || row.flag("nodownload")) return@file null
                val file = ArchiveAudioFile.parse(release.id, row.providerText("name", 1024),
                    row.optLong("size", -1), row.providerText("sha1", 40)) ?: return@file null
                row to file
            }.sortedByDescending { it.second.size }.distinctBy { it.second.format }
                .sortedBy { it.second.format }
            val (selected, file) = downloads.firstOrNull() ?: return@mapNotNull null
            val title = info.providerText("title") ?: selected.providerText("title")
                ?: original.substringAfterLast('/').substringBeforeLast('.').replace('_', ' ')
            SearchTrack(id, "${release.id}/$original", title,
                info.providerText("artist") ?: selected.providerText("artist") ?: release.artist,
                info.providerText("album") ?: release.title, release.pageUrl,
                downloads = downloads.map { SearchDownloadFile.Archive(it.second) },
                format = file.format.uppercase(Locale.ROOT),
                quality = selected.providerText("format")?.takeUnless { it.equals(file.format, ignoreCase = true) },
                disc = ordinal(info, "disc") ?: ordinal(info, "discnumber"), number = ordinal(info, "track") ?: ordinal(info, "tracknumber"),
                durationMs = durationMillis(info.optString("length")) ?: durationMillis(selected.optString("length")), release = release)
        }.sortedWith(compareBy<SearchTrack> { it.disc ?: 1 }.thenBy { it.number ?: Int.MAX_VALUE })
    }

    internal fun allowsDownload(license: String?): Boolean {
        val url = license?.toHttpUrlOrNull() ?: return false
        return url.host == "creativecommons.org" && url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty() &&
            url.port == (if (url.isHttps) 443 else 80) && licensePath.matches(url.encodedPath)
    }

    fun openDownload(file: ArchiveAudioFile, cancel: CancelScope): StreamResponse {
        var url = file.url
        repeat(4) {
            val response = access.openStream(url.toString(), emptyMap(), cancel)
            if (response.code !in 300..399) return response
            url = response.use {
                val destination = it.headers["Location"]?.let(url::resolve)
                destination?.takeIf(file::permits)
                    ?: throw WebImportError("Internet Archive redirected outside the requested audio file.")
            }
        }
        throw WebImportError("Internet Archive redirected too many times.")
    }

    private fun JSONObject.flag(key: String) = optString(key).lowercase(Locale.ROOT) in setOf("true", "1", "yes")
    private fun extension(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    private fun ordinal(row: JSONObject, key: String) = row.optString(key).substringBefore('/').trim().toIntOrNull()?.takeIf { it in 1..9999 }
}

private val archiveIdentifier = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}")
private val archiveStorageHost = Regex("[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.archive\\.org")
private val archiveSha1 = Regex("[0-9a-fA-F]{40}")

@ConsistentCopyVisibility
internal data class ArchiveAudioFile private constructor(
    val identifier: String, val name: String, val size: Long, val sha1: String,
) {
    val format get() = name.substringAfterLast('.').lowercase(Locale.ROOT)
    private val segments get() = listOf(identifier) + name.split('/')
    val url: HttpUrl get() = HttpUrl.Builder().scheme("https").host("archive.org").addPathSegment("download")
        .apply { segments.forEach(::addPathSegment) }.build()

    fun permits(destination: HttpUrl): Boolean {
        if (!destination.isHttps || destination.port != 443 || destination.encodedUsername.isNotEmpty() ||
            destination.encodedPassword.isNotEmpty() || destination.fragment != null || destination.query != null) return false
        val path = destination.pathSegments
        return when {
            destination.host == "archive.org" -> path == listOf("download") + segments
            archiveStorageHost.matches(destination.host) -> path.firstOrNull()?.toIntOrNull() != null &&
                path.getOrNull(1) == "items" && path.drop(2) == segments
            else -> false
        }
    }

    companion object {
        fun parse(identifier: String?, name: String?, size: Long, sha1: String?): ArchiveAudioFile? {
            if (identifier == null || !archiveIdentifier.matches(identifier) ||
                name == null || name.length !in 1..1024 || name.any(Char::isISOControl) || '\\' in name ||
                name.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
                name.substringAfterLast('.', "").lowercase(Locale.ROOT) !in searchDownloadFormats ||
                size !in 1..WEB_AUDIO_MAX_BYTES || sha1 == null || !archiveSha1.matches(sha1)) return null
            return ArchiveAudioFile(identifier, name, size, sha1.lowercase(Locale.ROOT))
        }
    }
}

internal fun durationMillis(value: String): Long? {
    val parts = value.trim().split(':')
    if (parts.size !in 1..3) return null
    val seconds = parts.foldIndexed(0.0) { index, total, part ->
        val amount = part.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        if (index > 0 && amount >= 60 || index < parts.lastIndex && amount % 1 != 0.0) return null
        total * 60 + amount
    }
    return (seconds * 1000).toLong().takeIf { it in 1..604_800_000 }
}
