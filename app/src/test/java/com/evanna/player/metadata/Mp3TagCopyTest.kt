package com.evanna.player.metadata

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class Mp3TagCopyTest {
    @Test fun preservesAudioAndTagVersionForId3v23AndId3v24() {
        for (version in listOf(3, 4)) {
            val name = "tags/id3v2$version.mp3"
            val fixture = sequenceOf(File("src/androidTest/assets/$name"),
                File("app/src/androidTest/assets/$name")).first(File::isFile).readBytes()
            val output = ByteArrayOutputStream()
            val body = rewriteMp3Tags(ByteArrayInputStream(fixture), output,
                mapOf(MusicTagField.TITLE to "Fixture".repeat(24))) {}
            val written = output.toByteArray()
            assertEquals(version.toByte(), written[3])
            assertArrayEquals(fixture.afterId3(), written.afterId3())
            assertArrayEquals(body, mp3BodyHash(ByteArrayInputStream(written)) {})
        }
    }

    @Test fun rejectsTagWideUnsynchronisationBeforeWritingAnyBytes() {
        val header = "ID3".toByteArray() + byteArrayOf(3, 0, 0x80.toByte(), 0, 0, 0, 0)
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            rewriteMp3Tags(ByteArrayInputStream(header), output, mapOf(MusicTagField.TITLE to "New")) {}
        }
        assertEquals(0, output.size())
    }

    private fun ByteArray.afterId3(): ByteArray {
        val bodySize = slice(6..9).fold(0) { size, byte -> (size shl 7) or (byte.toInt() and 127) }
        return copyOfRange(10 + bodySize, size)
    }
}
