package com.evanna.player.metadata

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream

private const val ID3_HEADER_SIZE = 10
private const val ID3_TAG_LIMIT = 16 * 1024 * 1024
private val id3Marker = "ID3".toByteArray()
private val mp3TextFrames = mapOf(
    MusicTagField.TITLE to "TIT2", MusicTagField.ARTIST to "TPE1", MusicTagField.ALBUM to "TALB",
    MusicTagField.ALBUM_ARTIST to "TPE2", MusicTagField.GENRE to "TCON", MusicTagField.COMPOSER to "TCOM",
    MusicTagField.YEAR to "TDRC",
)

internal fun supportsMp3TagCopy(field: MusicTagField): Boolean = field in mp3TextFrames

internal fun rewriteMp3Tags(source: InputStream, destination: OutputStream, edits: Map<MusicTagField, String?>,
    checkActive: () -> Unit): ByteArray {
    require(edits.isNotEmpty() && edits.all { (field, value) -> supportsMp3TagCopy(field) && (value == null || field.accepts(value)) })
    val input = PushbackInputStream(source, ID3_HEADER_SIZE)
    val id3 = readId3Header(input)
    val original = ByteArray(id3.length).also { DataInputStream(input).readFully(it) }
    val targets = edits.keys.map { mp3TextFrames.getValue(it) }.toMutableSet()
    if (MusicTagField.YEAR in edits) {
        targets.addAll(listOf("TYER", "TDAT", "TIME"))
        if (id3.version == 3 && edits[MusicTagField.YEAR]?.length?.let { it != 4 } == true) {
            throw IOException("ID3V23_REQUIRES_YEAR")
        }
    }
    val tag = ByteArrayOutputStream()
    var position = 0
    while (position < original.size && original[position] != 0.toByte()) {
        checkActive()
        if (original.size - position < ID3_HEADER_SIZE) throw IOException("ID3_INVALID_FRAME")
        val name = String(original, position, 4, Charsets.US_ASCII)
        if (name.any { it !in 'A'..'Z' && it !in '0'..'9' }) throw IOException("ID3_INVALID_FRAME")
        val length = id3Size(original, position + 4, id3.version == 4)
        if (length !in 1..(original.size - position - ID3_HEADER_SIZE)) throw IOException("ID3_INVALID_FRAME")
        val end = position + ID3_HEADER_SIZE + length
        if (name in targets) {
            if (original[position + 8] != 0.toByte() || original[position + 9] != 0.toByte()) {
                throw IOException("ID3_PROTECTED_FRAME")
            }
        } else {
            val discardOnEdit = if (id3.version == 3) 0x80 else 0x40
            if (original[position + 8].toInt() and discardOnEdit != 0) throw IOException("ID3_PROTECTED_FRAME")
            tag.write(original, position, end - position)
        }
        position = end
    }
    while (position < original.size) {
        if (original[position++] != 0.toByte()) throw IOException("ID3_INVALID_PADDING")
    }

    val frames = DataOutputStream(tag)
    for ((field, value) in edits) {
        if (value == null) continue
        val name = if (field == MusicTagField.YEAR && id3.version == 3) "TYER" else mp3TextFrames.getValue(field)
        val payload = value.toByteArray(Charsets.UTF_16)
        frames.write(name.toByteArray(Charsets.US_ASCII))
        if (id3.version == 4) frames.write(synchsafeId3Size(payload.size + 1)) else frames.writeInt(payload.size + 1)
        frames.writeShort(0)
        frames.writeByte(1)
        frames.write(payload)
    }
    if (tag.size() > ID3_TAG_LIMIT) throw IOException("ID3_TAG_TOO_LARGE")
    destination.write(id3Marker)
    destination.write(byteArrayOf(id3.version.toByte(), 0, 0))
    destination.write(synchsafeId3Size(tag.size()))
    tag.writeTo(destination)
    return copyEncodedAudio(input, destination, ByteArray(64 * 1024), checkActive)
}

internal fun mp3BodyHash(source: InputStream, checkActive: () -> Unit): ByteArray {
    val input = PushbackInputStream(source, ID3_HEADER_SIZE)
    val header = readId3Header(input)
    val data = DataInputStream(input)
    val buffer = ByteArray(64 * 1024)
    var remaining = header.length
    while (remaining > 0) {
        checkActive()
        val count = minOf(remaining, buffer.size)
        data.readFully(buffer, 0, count)
        remaining -= count
    }
    return copyEncodedAudio(data, null, buffer, checkActive)
}

private data class Id3Header(val version: Int, val length: Int)

private fun readId3Header(input: PushbackInputStream): Id3Header {
    val bytes = ByteArray(ID3_HEADER_SIZE).also { DataInputStream(input).readFully(it) }
    if (!bytes.copyOf(3).contentEquals(id3Marker)) {
        input.unread(bytes)
        return Id3Header(4, 0)
    }
    val version = bytes[3].toInt()
    // shortcut: plain ID3v2.3/v2.4 tags only; extend after the other header modes round-trip safely.
    if (version !in 3..4 || bytes[4] != 0.toByte() || bytes[5] != 0.toByte()) throw IOException("ID3_HEADER_UNSUPPORTED")
    val size = id3Size(bytes, 6, synchsafe = true)
    if (size > ID3_TAG_LIMIT) throw IOException("ID3_TAG_TOO_LARGE")
    return Id3Header(version, size)
}

private fun id3Size(bytes: ByteArray, start: Int, synchsafe: Boolean): Int {
    var size = 0
    for (index in start until start + 4) {
        val next = bytes[index].toInt() and 255
        if (synchsafe && next >= 128) throw IOException("ID3_INVALID_SIZE")
        size = (size shl if (synchsafe) 7 else 8) or next
    }
    return size
}

private fun synchsafeId3Size(size: Int): ByteArray =
    ByteArray(4) { index -> ((size ushr ((3 - index) * 7)) and 127).toByte() }
