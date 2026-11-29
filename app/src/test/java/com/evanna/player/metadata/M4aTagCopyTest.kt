package com.evanna.player.metadata

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

class M4aTagCopyTest {
    @Test fun aacAlacAndEac3AllRetainTheirMediaData() {
        val fixtures = listOf("decoder-seek/seek.m4a", "decoder-seek/seek-alac.m4a", "decoder-extended/surround-eac3.m4a")
        for (name in fixtures) {
            val fixture = sequenceOf(File("src/androidTest/assets/$name"),
                File("app/src/androidTest/assets/$name")).first(File::isFile).readBytes()
            val out = ByteArrayOutputStream()
            val hash = rewriteM4aTags(ByteArrayInputStream(fixture), out, mapOf(MusicTagField.GENRE to "Evanna copy fixture")) {}
            val copy = out.toByteArray()
            assertArrayEquals(name, m4aMediaHash(ByteArrayInputStream(fixture)) {}, hash)
            assertArrayEquals(name, hash, m4aMediaHash(ByteArrayInputStream(copy)) {})
            assertTrue(name, "Evanna copy fixture" in String(copy, Charsets.ISO_8859_1))
        }
    }

    @Test fun leavesMediaAtItsOriginalOffsetAndKeepsUnknownUserData() {
        val ftyp = atom("ftyp", "M4A ".toByteArray())
        val movie = atom("moov", atom("udta", atom("xQA1", "opaque user data".toByteArray())))
        val media = atom("mdat", byteArrayOf(10, 20, 30, 40))
        val original = ftyp + movie + media
        val out = ByteArrayOutputStream()
        rewriteM4aTags(ByteArrayInputStream(original), out, mapOf(MusicTagField.TITLE to "Copied title")) {}
        val copy = out.toByteArray()
        assertArrayEquals(media, copy.copyOfRange(ftyp.size + movie.size, original.size))
        assertTrue("opaque user data" in String(copy.copyOfRange(original.size, copy.size), Charsets.ISO_8859_1))
        assertTrue("Copied title" in String(copy.copyOfRange(original.size, copy.size), Charsets.ISO_8859_1))
    }

    private fun atom(type: String, data: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + data.size).putInt(data.size + 8).put(type.toByteArray(Charsets.ISO_8859_1)).put(data).array()
}
