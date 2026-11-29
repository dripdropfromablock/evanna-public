package com.evanna.player.metadata

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

private const val M4A_MOVIE_LIMIT = 8 * 1024 * 1024
private val m4aTextAtoms = mapOf(
    MusicTagField.TITLE to "©nam", MusicTagField.ARTIST to "©ART", MusicTagField.ALBUM to "©alb",
    MusicTagField.ALBUM_ARTIST to "aART", MusicTagField.GENRE to "©gen", MusicTagField.COMPOSER to "©wrt",
    MusicTagField.YEAR to "©day",
)

internal fun supportsM4aTagCopy(field: MusicTagField): Boolean = field in m4aTextAtoms

internal fun rewriteM4aTags(source: InputStream, destination: OutputStream, edits: Map<MusicTagField, String?>,
    checkActive: () -> Unit): ByteArray {
    require(edits.isNotEmpty() && edits.all { (field, value) -> supportsM4aTagCopy(field) && (value == null || field.accepts(value)) })
    return streamM4a(source, destination, edits, checkActive)
}

internal fun m4aMediaHash(source: InputStream, checkActive: () -> Unit): ByteArray =
    streamM4a(source, null, emptyMap(), checkActive)

private fun streamM4a(source: InputStream, destination: OutputStream?, edits: Map<MusicTagField, String?>,
    checkActive: () -> Unit): ByteArray {
    val input = DataInputStream(source)
    val buffer = ByteArray(64 * 1024)
    val hash = MessageDigest.getInstance("SHA-256")
    var newMovie: ByteArray? = null
    var hasMovie = false
    var hasMedia = false
    while (true) {
        checkActive()
        val box = readM4aHeader(input) ?: break
        var remaining = box.size - box.bytes.size
        // shortcut: finite, unfragmented files with one standard movie atom; extend after other layouts round-trip.
        if (box.type == "moof") throw IOException("M4A_FRAGMENTED")
        if (box.type == "moov") {
            if (hasMovie) throw IOException("M4A_MULTIPLE_MOVIES")
            hasMovie = true
        }
        if (box.type == "moov" && destination != null) {
            if (remaining > M4A_MOVIE_LIMIT) throw IOException("M4A_MOVIE_TOO_LARGE")
            val movie = ByteArray(remaining.toInt()).also(input::readFully)
            newMovie = editM4aMovie(movie, edits)
            // Keep every media byte at its original offset so the existing chunk tables still apply.
            "free".toByteArray(Charsets.ISO_8859_1).copyInto(box.bytes, destinationOffset = 4)
            destination.write(box.bytes)
            buffer.fill(0)
            while (remaining > 0) {
                checkActive()
                val count = minOf(remaining, buffer.size.toLong()).toInt()
                destination.write(buffer, 0, count)
                remaining -= count
            }
        } else {
            destination?.write(box.bytes)
            while (remaining > 0) {
                checkActive()
                val count = minOf(remaining, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, count)
                if (box.type == "mdat") {
                    hash.update(buffer, 0, count)
                    hasMedia = true
                }
                destination?.write(buffer, 0, count)
                remaining -= count
            }
        }
    }
    if (!hasMovie || !hasMedia) throw IOException("M4A_MEDIA_REQUIRED")
    if (destination != null) destination.write(m4aAtom("moov", checkNotNull(newMovie)))
    return hash.digest()
}

private data class M4aHeader(val type: String, val size: Long, val bytes: ByteArray)

private fun readM4aHeader(input: DataInputStream): M4aHeader? {
    val first = input.read()
    if (first < 0) return null
    val header = ByteArray(8)
    header[0] = first.toByte()
    input.readFully(header, 1, 7)
    val type = String(header, 4, 4, Charsets.ISO_8859_1)
    val basicSize = ByteBuffer.wrap(header).int.toLong() and 0xffffffffL
    val bytes: ByteArray
    val size: Long
    if (basicSize == 1L) {
        val extended = ByteArray(8).also(input::readFully)
        bytes = header + extended
        size = ByteBuffer.wrap(extended).long
    } else {
        bytes = header
        size = basicSize
    }
    if (size < bytes.size) throw IOException("M4A_ATOM_SIZE_UNSUPPORTED")
    return M4aHeader(type, size, bytes)
}

private fun editM4aMovie(movie: ByteArray, edits: Map<MusicTagField, String?>): ByteArray {
    eachTagAtom(movie) { type, _, _ ->
        if (type == "cmov") throw IOException("M4A_COMPRESSED_MOVIE")
    }
    val changed = updateTagAtom(movie, "udta") { userData ->
        updateTagAtom(userData, "meta") { meta ->
            val prefix = if (meta.isEmpty()) ByteArray(4) else meta.copyOfRange(0, minOf(4, meta.size))
            if (prefix.size != 4 || prefix.any { it != 0.toByte() }) throw IOException("M4A_METADATA_UNSUPPORTED")
            var items = meta.copyOfRange(prefix.size.coerceAtMost(meta.size), meta.size)
            var hasHandler = false
            eachTagAtom(items) { type, _, _ ->
                if (type == "keys") throw IOException("M4A_KEYED_METADATA")
                if (type == "hdlr") hasHandler = true
            }
            if (!hasHandler) {
                val handler = ByteBuffer.allocate(25).putInt(0).putInt(0)
                    .put("mdir".toByteArray()).put("appl".toByteArray()).array()
                items = m4aAtom("hdlr", handler) + items
            }
            prefix + updateTagAtom(items, "ilst") { list ->
                val newList = ByteArrayOutputStream()
                val targets = edits.keys.map { m4aTextAtoms.getValue(it) }.toSet()
                eachTagAtom(list) { type, start, end ->
                    if (type !in targets) newList.write(list, start, end - start)
                }
                for ((field, value) in edits) {
                    if (value == null) continue
                    val text = value.toByteArray()
                    val typedData = ByteBuffer.allocate(8 + text.size).putInt(1).putInt(0).put(text).array()
                    newList.write(m4aAtom(m4aTextAtoms.getValue(field), m4aAtom("data", typedData)))
                }
                newList.toByteArray()
            }
        }
    }
    if (changed.size > M4A_MOVIE_LIMIT) throw IOException("M4A_MOVIE_TOO_LARGE")
    return changed
}

private fun updateTagAtom(parent: ByteArray, kind: String, edit: (ByteArray) -> ByteArray): ByteArray {
    val result = ByteArrayOutputStream()
    var found = false
    eachTagAtom(parent) { type, start, end ->
        if (type == kind) {
            if (found) throw IOException("M4A_DUPLICATE_METADATA")
            found = true
            result.write(m4aAtom(kind, edit(parent.copyOfRange(start + 8, end))))
        } else result.write(parent, start, end - start)
    }
    if (!found) result.write(m4aAtom(kind, edit(ByteArray(0))))
    return result.toByteArray()
}

private inline fun eachTagAtom(parent: ByteArray, action: (type: String, start: Int, end: Int) -> Unit) {
    val buffer = ByteBuffer.wrap(parent)
    while (buffer.hasRemaining()) {
        val start = buffer.position()
        if (buffer.remaining() < 8) throw IOException("M4A_BROKEN_METADATA")
        val size = buffer.int
        if (size !in 8..(parent.size - start)) throw IOException("M4A_BROKEN_METADATA")
        val end = start + size
        action(String(parent, start + 4, 4, Charsets.ISO_8859_1), start, end)
        buffer.position(end)
    }
}

private fun m4aAtom(type: String, payload: ByteArray): ByteArray =
    ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size).put(type.toByteArray(Charsets.ISO_8859_1)).put(payload).array()
