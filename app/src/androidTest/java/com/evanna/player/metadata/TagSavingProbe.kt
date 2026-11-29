package com.evanna.player.metadata

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.evanna.player.library.LibraryDatabase
import com.evanna.player.library.LibraryScanSource
import com.evanna.player.library.SafLibrarySource
import com.evanna.player.library.inspectLibraryDocument
import com.evanna.player.library.scanLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Only a newly created fixture folder and a disposable index; existing audio and grants are preserved. */
internal object TagSavingProbe {
    fun run(instrumentation: Instrumentation): String = runBlocking {
        val context = instrumentation.targetContext
        val resolver = context.contentResolver
        val grant = resolver.persistedUriPermissions.firstOrNull {
            it.isReadPermission && it.uri.authority == "com.android.externalstorage.documents" && DocumentsContract.isTreeUri(it.uri)
        } ?: error("A local test music-folder grant is required")
        val tree = grant.uri
        val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val databaseName = "tag-saving-probe.db"
        var directory: Uri? = null
        try {
            resolver.takePersistableUriPermission(tree, access)
            check(context.canWriteTags(tree))
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            directory = checkNotNull(DocumentsContract.createDocument(resolver, root,
                DocumentsContract.Document.MIME_TYPE_DIR, "Evanna-tag-save-check-${UUID.randomUUID()}"))
            val filename = "fixture.flac"
            val audio = checkNotNull(DocumentsContract.createDocument(resolver, directory, "audio/flac", filename))
            val original = instrumentation.context.assets.open("tags/album.flac").use { it.readBytes() }
            resolver.openOutputStream(audio, "wt")!!.use { it.write(original) }
            val embedded = inspectLibraryDocument(resolver, audio).tagValues()
            val source = MusicTagSource("fixture", audio.toString(), "Fixture", null, null, null,
                tree.toString(), "Fixture", filename, TagFileStatus.READABLE)
            val onlineTags = mapOf(MusicTagField.TITLE to "Fixture \t\u00a0Song", MusicTagField.ARTIST to "\u0085The\tArtist\u00a0")
            val candidate = OnlineTagTrack(mapOf(MusicTagField.TITLE to "Fixture Song", MusicTagField.ARTIST to "The Artist"), null)
            val match = OnlineTagMatch(TagOrigin(OnlineTagProvider.MUSICBRAINZ, "7dcbf5dd-80cc-413e-9594-9134d6e4cf97"),
                emptyMap(), listOf(candidate))
            check(onlineTagSuggestions(listOf(TagAuditEntry(source, onlineTags)), match).single().first.source.id == source.id)

            val parent = DocumentsContract.getDocumentId(directory)
            val sidecarName = tagSidecarName(filename)
            suspend fun siblings() = TagSidecarFolders(context).sidecars(tree, parent)
            suspend fun values() = checkNotNull(TagSidecarFolders(context).read(source)).values
            suspend fun preview(value: String): TagFilePreview {
                val current = TagSidecarFolders(context).read(source)?.applyTo(embedded) ?: embedded
                return TagFilePreview(source, listOf(TagValueChange(MusicTagField.GENRE, current[MusicTagField.GENRE], value)))
            }
            suspend fun expectIo(message: String?, action: suspend () -> Unit) {
                val failure = runCatching { action() }.exceptionOrNull()
                check(failure is IOException && (message == null || failure.message == message)) { "Expected $message, got $failure" }
            }

            val field = listOf(MusicTagField.TITLE, MusicTagField.ALBUM, MusicTagField.ARTIST,
                MusicTagField.ALBUM_ARTIST, MusicTagField.GENRE, MusicTagField.COMPOSER).first { it in embedded }
            val originalTag = checkNotNull(embedded[field])
            saveTagSidecar(context, TagFilePreview(source, listOf(TagValueChange(field, originalTag, null))), null)
            val cleared = checkNotNull(TagSidecarFolders(context).read(source))
            check(field in cleared.values && cleared.values[field] == null && field !in cleared.applyTo(embedded))
            val replaced = TagAuditEntry(source, cleared.applyTo(embedded), embedded, overridden = cleared.values.keys)
            val inherit = previewTagEdits(listOf(replaced), mapOf(field to TagChange.UseEmbedded), fillMissing = false).single()
            saveTagSidecar(context, inherit, null)
            val inherited = checkNotNull(TagSidecarFolders(context).read(source))
            check(field !in inherited.values && inherited.applyTo(embedded)[field] == originalTag)

            saveTagSidecar(context, preview("Fixture first"), null)
            check(values()[MusicTagField.GENRE] == "Fixture first")
            val stale = preview("Stale edit")
            saveTagSidecar(context, preview("Fixture second"), null)
            expectIo("SOURCE_CHANGED") { saveTagSidecar(context, stale, null) }
            check(values()[MusicTagField.GENRE] == "Fixture second")

            val version = checkNotNull(TagSidecarFolders(context).documentVersion(audio))
            val snapshot = TagReadSnapshot(version, embedded, TagSidecarFolders(context).read(source))
            val revisionPreview = preview("Stale revision").copy(snapshot = snapshot)
            val composer = snapshot.sidecar?.applyTo(embedded)?.get(MusicTagField.COMPOSER)
            saveTagSidecar(context, TagFilePreview(source,
                listOf(TagValueChange(MusicTagField.COMPOSER, composer, "External fixture change"))), null)
            expectIo("SOURCE_CHANGED") { saveTagSidecar(context, revisionPreview, null) }
            check(values()[MusicTagField.COMPOSER] == "External fixture change")

            val updatedSnapshot = snapshot.copy(sidecar = TagSidecarFolders(context).read(source))
            val audioPreview = preview("Stale audio").copy(snapshot = updatedSnapshot)
            resolver.openOutputStream(audio, "wa")!!.use { it.write(0) }
            expectIo("SOURCE_CHANGED") { saveTagSidecar(context, audioPreview, null) }
            resolver.openOutputStream(audio, "wt")!!.use { it.write(original) }

            val cancelled = Job().apply { cancel() }
            check(runCatching {
                withContext(cancelled) { saveTagSidecar(context, preview("Cancelled edit"), null) }
            }.exceptionOrNull() is CancellationException)
            check(values()[MusicTagField.GENRE] == "Fixture second")

            val sidecar = checkNotNull(siblings()[sidecarName])
            val validBytes = readTagSidecarBytes(resolver, sidecar)
            resolver.openOutputStream(sidecar, "wt")!!.use { it.write("invalid json".toByteArray()) }
            expectIo("INVALID_SIDECAR") { saveTagSidecar(context, stale, null) }
            resolver.openOutputStream(sidecar, "wt")!!.use { it.write(validBytes) }

            // This is the on-disk state of a process interrupted between the two publication renames.
            checkNotNull(DocumentsContract.renameDocument(resolver, sidecar, "$sidecarName.bak"))
            val partial = checkNotNull(DocumentsContract.createDocument(resolver, directory,
                "application/octet-stream", ".evanna-${UUID.randomUUID()}.partial"))
            resolver.openOutputStream(partial, "wt")!!.use { it.write("incomplete".toByteArray()) }
            check(values()[MusicTagField.GENRE] == "Fixture second")
            context.deleteDatabase(databaseName)
            LibraryDatabase(context, databaseName).use { store ->
                store.addRoot(tree.toString(), "Tag save fixture", false)
                val saf = SafLibrarySource(context, tree)
                val fixture = saf.children(DocumentsContract.getTreeDocumentId(tree)).single { it.id == parent }
                val scan = object : LibraryScanSource by saf { override suspend fun root() = fixture }
                scanLibrary(tree.toString(), store, scan)
                check(store.page().songs.single().musicTags.genre == "Fixture second")
                saveTagSidecar(context, preview("Fixture third"), null)
                scanLibrary(tree.toString(), store, scan)
                check(store.page().songs.single().musicTags.genre == "Fixture third")
                check(siblings().keys == setOf(sidecarName))
            }
            check(DocumentsContract.deleteDocument(resolver, partial))

            val saved = checkNotNull(siblings()[sidecarName])
            check(DocumentsContract.deleteDocument(resolver, saved))
            val collision = checkNotNull(DocumentsContract.createDocument(resolver, directory,
                DocumentsContract.Document.MIME_TYPE_DIR, sidecarName))
            expectIo(null) { saveTagSidecar(context, TagFilePreview(source,
                listOf(TagValueChange(MusicTagField.GENRE, embedded[MusicTagField.GENRE], "Collision edit"))), null) }
            check(DocumentsContract.deleteDocument(resolver, collision))
            check(siblings().isEmpty())

            if (!grant.isWritePermission) {
                resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                val failure = runCatching { saveTagSidecar(context, preview("Revoked edit"), null) }.exceptionOrNull()
                check(failure is SecurityException && failure.message == "WRITE_GRANT_REQUIRED")
                resolver.takePersistableUriPermission(tree, access)
            }
            val unchanged = resolver.openInputStream(audio)!!.use { it.readBytes() }
            check(original.contentEquals(unchanged)) { "Tag saving changed the original audio" }
            "Real Android folder saves/replacement, stale edits, cancellation, corrupt sidecars, interrupted-publication recovery, rescan, name collision and revoked write access passed; original audio bytes unchanged."
        } finally {
            directory?.let { check(DocumentsContract.deleteDocument(resolver, it)) }
            if (!grant.isWritePermission) resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            context.deleteDatabase(databaseName)
        }
    }
}
