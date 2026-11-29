package com.evanna.player.metadata

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.evanna.player.decoder.NativeDecoder
import com.evanna.player.decoder.metadataText
import com.evanna.player.library.isLocalTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal enum class TaggedCopyFormat(val extension: String, val codecs: Set<String>) {
    FLAC("flac", setOf("flac")), MP3("mp3", setOf("mp3")), M4A("m4a", setOf("aac", "alac", "eac3"));

    fun supports(field: MusicTagField): Boolean = when (this) {
        FLAC -> supportsFlacTagCopy(field)
        MP3 -> supportsMp3TagCopy(field)
        M4A -> supportsM4aTagCopy(field)
    }
}

internal fun TagFilePreview.copyFormat(): TaggedCopyFormat? = TaggedCopyFormat.entries.firstOrNull { format ->
    source.filename.endsWith(".${format.extension}", ignoreCase = true) &&
        changes.any { !it.useEmbedded } && changes.all { it.useEmbedded || format.supports(it.field) }
}

/** The source URI is only opened for reading. A new document is published after the staged copy verifies. */
internal suspend fun saveTaggedMusicCopy(context: Context, folder: Uri, file: TagFilePreview): String = withContext(Dispatchers.IO) {
    val format = requireNotNull(file.copyFormat())
    if (!isLocalTree(context, folder)) throw IOException("LOCAL_FOLDER_REQUIRED")
    val resolver = context.contentResolver
    val source = Uri.parse(file.source.uri)
    val active = { coroutineContext.ensureActive() }
    val stage = File.createTempFile("tagged-", ".${format.extension}", context.cacheDir)
    try {
        val folders = TagSidecarFolders(context)
        val version = folders.documentVersion(source)
        if (version?.name != file.source.filename || (file.snapshot != null && file.snapshot.document != version)) {
            throw IOException("SOURCE_CHANGED")
        }
        val signal = CancellationSignal()
        val descriptor = resolver.openFileDescriptor(source, "r", signal) ?: throw IOException("SOURCE_UNAVAILABLE")
        val (expected, audioHash) = ParcelFileDescriptor.AutoCloseInputStream(descriptor).buffered().use { input ->
            val info = NativeDecoder.inspect(descriptor.fd, signal)
            val current = info.tagValues()
            if (info.codec !in format.codecs || (file.snapshot != null && file.snapshot.embedded != current) ||
                (file.snapshot == null && file.changes.any { current[it.field] != it.before })) throw IOException("SOURCE_CHANGED")
            val edits = file.changes.filterNot { it.useEmbedded }.associate { it.field to it.after }
            val patch = edits.filter { (field, after) -> current[field] != after }
            if (patch.isEmpty()) throw IOException("NO_COPY_CHANGES")
            val expected = current.toMutableMap().apply {
                for ((field, value) in patch) {
                    val normalized = value?.let { metadataText(it.toByteArray()) }
                    if (normalized == null) remove(field) else put(field, normalized)
                }
            }
            expected to stage.outputStream().buffered().use { output ->
                when (format) {
                    TaggedCopyFormat.FLAC -> rewriteFlacTags(input, output, patch, active)
                    TaggedCopyFormat.MP3 -> rewriteMp3Tags(input, output, patch, active)
                    TaggedCopyFormat.M4A -> rewriteM4aTags(input, output, patch, active)
                }
            }
        }
        ParcelFileDescriptor.open(stage, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            val info = NativeDecoder.inspect(fd.fd, signal)
            if (info.codec !in format.codecs || info.tagValues() != expected) throw IOException("TAGS_DID_NOT_VERIFY")
        }
        val stagedHash = stage.inputStream().buffered().use { input ->
            when (format) {
                TaggedCopyFormat.FLAC -> flacFramesHash(input, active)
                TaggedCopyFormat.MP3 -> mp3BodyHash(input, active)
                TaggedCopyFormat.M4A -> m4aMediaHash(input, active)
            }
        }
        if (!stagedHash.contentEquals(audioHash)) throw IOException("AUDIO_DID_NOT_VERIFY")
        if (folders.documentVersion(source) != version) throw IOException("SOURCE_CHANGED")
        active()
        publishTaggedCopy(resolver, folder, source, file.source.filename, format.extension, stage, active)
    } finally {
        stage.delete()
    }
}

private fun publishTaggedCopy(resolver: ContentResolver, folder: Uri, source: Uri, sourceName: String, extension: String, stage: File,
    checkActive: () -> Unit): String {
    val directory = DocumentsContract.getTreeDocumentId(folder)
    val parent = DocumentsContract.buildDocumentUriUsingTree(folder, directory)
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, directory)
    val knownNames = resolver.query(children, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
        buildSet<String> {
            while (cursor.moveToNext()) {
                checkActive()
                cursor.getString(0)?.let { add(it.lowercase(Locale.ROOT)) }
            }
        }
    } ?: throw IOException("DESTINATION_UNAVAILABLE")
    val basename = sourceName.substringBeforeLast('.').replace('/', '_').replace('\\', '_').take(150).ifBlank { "Audio" }
    val name = (1..1000).asSequence().map { number ->
        if (number == 1) "$basename (tagged).$extension" else "$basename (tagged $number).$extension"
    }.firstOrNull { it.lowercase(Locale.ROOT) !in knownNames } ?: throw IOException("DESTINATION_NAME_UNAVAILABLE")
    checkActive()
    var created = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", ".${UUID.randomUUID()}.partial")
        ?: throw IOException("DESTINATION_UNWRITABLE")
    if (sameMusicDocument(source, created)) throw IOException("DESTINATION_IS_SOURCE")
    var success = false
    try {
        val length = stage.length()
        val expected = resolver.openOutputStream(created, "wt")?.buffered()?.use { output ->
            stage.inputStream().buffered().use { input -> transferTaggedBytes(input, output, length, checkActive) }
        } ?: throw IOException("DESTINATION_UNWRITABLE")
        val actual = resolver.openInputStream(created)?.buffered()?.use { transferTaggedBytes(it, null, length, checkActive) }
            ?: throw IOException("DESTINATION_UNREADABLE")
        if (!actual.contentEquals(expected)) throw IOException("DESTINATION_COPY_MISMATCH")
        checkActive()
        created = DocumentsContract.renameDocument(resolver, created, name) ?: throw IOException("DESTINATION_RENAME_FAILED")
        if (sameMusicDocument(source, created)) throw IOException("DESTINATION_IS_SOURCE")
        val published = resolver.openInputStream(created)?.buffered()?.use { transferTaggedBytes(it, null, length, checkActive) }
            ?: throw IOException("DESTINATION_UNREADABLE")
        if (!published.contentEquals(expected)) throw IOException("DESTINATION_COPY_MISMATCH")
        success = true
        return runCatching {
            resolver.query(created, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: name
    } finally {
        if (!success && !sameMusicDocument(source, created)) runCatching { DocumentsContract.deleteDocument(resolver, created) }
    }
}

private fun sameMusicDocument(left: Uri, right: Uri): Boolean = left.authority == right.authority &&
    DocumentsContract.getDocumentId(left) == DocumentsContract.getDocumentId(right)

private fun transferTaggedBytes(input: InputStream, output: OutputStream?, length: Long, checkActive: () -> Unit): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var copied = 0L
    while (true) {
        checkActive()
        val count = input.read(buffer)
        if (count < 0) break
        copied += count
        if (copied > length) throw IOException("UNEXPECTED_COPY_SIZE")
        hash.update(buffer, 0, count)
        output?.write(buffer, 0, count)
    }
    if (copied != length) throw IOException("INCOMPLETE_TAGGED_COPY")
    return hash.digest()
}
