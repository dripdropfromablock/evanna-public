package com.evanna.player.library

import android.content.Context
import android.util.LruCache
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reads a song's lyrics on demand: its embedded tags (through the cover reader's local-only path, never the playback
 * decoder), the .lrc beside it, then lyrics found online and kept in Evanna.
 */
internal class EmbeddedLyrics(private val database: LibraryDatabase) {
    private val none = Lyrics(emptyList())
    // The decoder cache follows the document version. Small sidecar files are read separately.
    private val embeddedCache = LruCache<String, Lyrics>(32)
    private val writes = Mutex()

    suspend fun song(context: Context, id: String): Lyrics? = selection(context, id, null).lyrics

    suspend fun file(context: Context, id: String, uri: String): Lyrics? = selection(context, id, uri).lyrics

    suspend fun selection(context: Context, id: String, uri: String?): LyricsSelection = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val key = lyricsIdentity(id, uri)
        val stored = app.getSharedPreferences("lyrics-source", Context.MODE_PRIVATE).getString(key, null)
        val preference = LyricsSource.entries.firstOrNull { it.name == stored } ?: LyricsSource.AUTOMATIC
        val found = if (uri == null) database.artworkSource(id) else directSource(id, uri)
        val place = if (uri == null) database.songPlace(id) else directPlace(app, uri)
        val fetched = readFetched(app, key, id)
        val beside = place?.let { at ->
            try { LyricsFiles.readBeside(app, at)?.let(::parseLyrics) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }
        val embedded = found?.let { source ->
            try {
                if (!source.available) throw IOException("LYRICS_SOURCE_UNAVAILABLE")
                if (uri != null) bestLyrics(readLocalDecoder(app, source.uri) { it.lyrics() })
                else {
                    val cached = embeddedCache.get(source.key) ?: (bestLyrics(readLocalDecoder(app, source.uri) { it.lyrics() }) ?: none)
                        .also { embeddedCache.put(source.key, it) }
                    cached.takeUnless { it === none }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (fetched == null && beside == null) throw failure
                null
            }
        }
        LyricsVersions(embedded, beside, fetched).resolve(preference)
    }

    suspend fun choose(context: Context, id: String, uri: String?, choice: LyricsSource) = withContext(Dispatchers.IO) {
        val key = lyricsIdentity(id, uri)
        val change = context.getSharedPreferences("lyrics-source", Context.MODE_PRIVATE).edit()
        if (choice == LyricsSource.AUTOMATIC) change.remove(key) else change.putString(key, choice.name)
        if (!change.commit()) throw IOException("LYRICS_CHOICE_UNSAVED")
    }

    suspend fun keepFetched(context: Context, id: String, uri: String?, text: String) = withContext(Dispatchers.IO) {
        writes.withLock { LyricsFiles.writeSaved(context, fetchedKey(lyricsIdentity(id, uri)), text) }
    }

    private fun readFetched(context: Context, key: String, legacyId: String): Lyrics? =
        (LyricsFiles.readSaved(context, fetchedKey(key)) ?: LyricsFiles.readSaved(context, legacyId))?.let(::parseLyrics)

    private fun fetchedKey(key: String) = "lrclib:$key"

    private fun lyricsIdentity(id: String, uri: String?): String =
        if (uri == null) id else artworkKey("lyrics", uri, null, null, "document")

    private fun directPlace(context: Context, value: String): SongPlace? {
        val uri = Uri.parse(value)
        if (!DocumentsContract.isDocumentUri(context, uri)) return null
        val documentId = DocumentsContract.getDocumentId(uri)
        return database.playlistFiles(documentId = documentId).firstOrNull {
            it.available && Uri.parse(it.uri).authority == uri.authority
        }?.let { file -> file.entry.fileName?.let { SongPlace(file.root, documentId, it) } }
    }

    data class Kept(val place: LyricsPlace)

    /** Checks the current sources without trusting a cached absence of lyrics. */
    suspend fun hasLibraryLyrics(app: Context, id: String, folders: LyricsFiles.FolderIndex): Boolean = withContext(Dispatchers.IO) {
        val source = database.artworkSource(id)?.takeIf { it.available } ?: throw IOException("LYRICS_SOURCE_UNAVAILABLE")
        val place = database.songPlace(id) ?: throw IOException("LYRICS_SOURCE_UNAVAILABLE")
        hasLyrics(app, id, source, place, folders)
    }

    private suspend fun hasLyrics(app: Context, id: String, source: ArtworkSource, place: SongPlace,
        folders: LyricsFiles.FolderIndex): Boolean =
        readFetched(app, id, id) != null ||
            LyricsFiles.readBeside(app, place, folders)?.let(::parseLyrics) != null ||
            bestLyrics(readLocalDecoder(app, source.uri) { it.lyrics() }) != null

    suspend fun keepMissing(app: Context, id: String, match: LyricsLookup.Match, folders: LyricsFiles.FolderIndex): Kept? =
        withContext(Dispatchers.IO) {
            writes.withLock {
                val source = database.artworkSource(id)?.takeIf { it.available } ?: throw IOException("LYRICS_SOURCE_UNAVAILABLE")
                val place = database.songPlace(id) ?: throw IOException("LYRICS_SOURCE_UNAVAILABLE")
                if (hasLyrics(app, id, source, place, folders)) return@withLock null
                val beside = LyricsFiles.writeBeside(app, place, match.text, folders)
                if (!beside && LyricsFiles.readBeside(app, place, folders)?.let(::parseLyrics) != null) return@withLock null
                store(app, id, match.text, beside)
            }
        }

    /**
     * Keeps lyrics found online for a library song ([uri] null) or a single opened file: as a .lrc beside the song when its
     * folder lets Evanna write, else in Evanna. Either way the song shows them at once.
     */
    suspend fun keep(context: Context, id: String, uri: String?, text: String): Kept = withContext(Dispatchers.IO) {
        writes.withLock {
            val app = context.applicationContext
            val place = if (uri == null) database.songPlace(id) else null
            val beside = place != null && LyricsFiles.writeBeside(app, place, text)
            store(app, if (uri == null) id else fetchedKey(lyricsIdentity(id, uri)), text, beside)
        }
    }

    private fun store(app: Context, id: String, text: String, beside: Boolean): Kept {
        if (beside) LyricsFiles.deleteSaved(app, id) else LyricsFiles.writeSaved(app, id, text)
        return Kept(if (beside) LyricsPlace.BESIDE_SONG else LyricsPlace.IN_APP)
    }


}
