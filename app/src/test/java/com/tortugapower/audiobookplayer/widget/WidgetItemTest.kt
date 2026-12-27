package com.tortugapower.audiobookplayer.widget

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.CoverArtResolver
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the widget shows for a book or a volume, the same in all its parts */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WidgetItemTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun item(type: ItemType, author: String? = null, artworkURL: String? = null) =
        LibraryItemEntity(uuid = "id", title = "Dune", author = author, relativePath = "Dune", type = type, artworkURL = artworkURL)

    @Test fun `a volume shows its file count in words, or the author typed for it`() {
        assertEquals("2 Chapters", widgetAuthor(context, item(ItemType.BOUND, author = "2")))
        assertEquals("Frank Herbert", widgetAuthor(context, item(ItemType.BOUND, author = "Frank Herbert")))
    }

    @Test fun `a book without an author says so`() {
        assertEquals("Unknown author", widgetAuthor(context, item(ItemType.BOOK, author = "")))
        assertEquals("Unknown author", widgetAuthor(context, item(ItemType.BOOK, author = null)))
    }

    /** A volume's cover comes from its files, saved under the volume's own id */
    @Test fun `without a cover of its own, an item uses the one the library saved for it`() {
        val saved = CoverArtResolver.cacheFile(context, "id").path

        assertEquals(saved, widgetArtwork(context, item(ItemType.BOUND)))
        assertEquals(saved, widgetArtwork(context, item(ItemType.BOUND, artworkURL = "")))
        assertEquals("https://host/a.jpg", widgetArtwork(context, item(ItemType.BOUND, artworkURL = "https://host/a.jpg")))
    }
}
