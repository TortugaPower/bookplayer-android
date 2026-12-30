package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerNameTest {

    @Test fun `a book's title is suggested as it is`() {
        for (title in listOf("Ender's Game", "Dune: Part One", "Who Goes There?", "10% Happier", "Dr. Jekyll and Mr. Hyde", "J.R.R. Tolkien", "三体")) {
            assertEquals(title, ContainerName.suggested(title))
            assertTrue(ContainerName.isName(title))
        }
    }

    @Test fun `the name of an audio file is suggested without its extension`() {
        assertEquals("01", ContainerName.suggested("01.mp3"))
        assertEquals("Dr. Golf", ContainerName.suggested("Dr. Golf.M4B"))
    }

    @Test fun `a slash becomes a dash`() {
        assertEquals("11-22-63", ContainerName.of("11/22/63"))
        assertEquals("11-22-63", ContainerName.suggested("11/22/63"))
    }

    @Test fun `a long name is cut to what a directory's name can hold`() {
        assertEquals("a".repeat(255), ContainerName.of("a".repeat(300)))
        // 2, 3 and 4 bytes a letter: only whole ones are kept.
        assertEquals("я".repeat(127), ContainerName.of("я".repeat(200)))
        assertEquals("三".repeat(85), ContainerName.of("三".repeat(200)))
        assertEquals("a" + "🎧".repeat(63), ContainerName.of("a" + "🎧".repeat(100)))
        // The cut can leave a space at the end.
        assertEquals("a".repeat(254), ContainerName.of("a".repeat(254) + " b"))
    }

    @Test fun `spaces around a typed name aren't part of it`() {
        assertEquals("My Books", ContainerName.of(" My Books "))
    }

    @Test fun `a name is taken by any item at its path, whatever its title and case`() {
        val siblings = listOf(
            LibraryItemEntity(uuid = "v", title = "Renamed", relativePath = "Shelf/Golf", type = ItemType.BOUND),
            LibraryItemEntity(uuid = "b", title = "Hotel", relativePath = "Shelf/01.mp3", type = ItemType.BOOK),
        )
        assertFalse(ContainerName.isFree("golf", siblings))
        assertFalse(ContainerName.isFree("01.mp3", siblings))
        assertTrue(ContainerName.isFree("Renamed", siblings))
        assertTrue(ContainerName.isFree("Shelf", siblings))
    }

    @Test fun `blank names and paths of their own aren't names`() {
        for (name in listOf("", " ", ".", "..")) assertFalse(ContainerName.isName(name))
    }
}
