package com.evanna.player.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AlbumSleeveTest {
    @Test
    fun unknownAlbumsWithDifferentAlbumArtistsHaveDifferentPatterns() {
        val untagged = AlbumIdentity(null, null)
        val tagged = AlbumIdentity(null, "Evanna ensemble é")

        assertNotEquals(albumSleevePattern(untagged.key), albumSleevePattern(tagged.key))
        assertEquals(albumSleevePattern(tagged.key), albumSleevePattern(tagged.copy().key))
    }
}
