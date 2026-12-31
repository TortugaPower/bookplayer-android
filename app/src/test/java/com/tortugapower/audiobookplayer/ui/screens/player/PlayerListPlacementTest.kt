package com.tortugapower.audiobookplayer.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Window sizes in dp: Pixel Fold inner screen ~851 x 883 (883 x 851 rotated); Galaxy Z Flip inner screen ~411 x 1005
 * (1005 x 411 sideways), its half above the fold in Flex Mode ~411 x 450.
 */
class PlayerListPlacementTest {

    @Test
    fun `held like a book, the lists go beside the player, flat or half open`() {
        assertEquals(PlayerListPlacement.BESIDE, PlayerListPlacement.of(foldIsVertical = true, halfOpened = false, windowHeightDp = 883f))
        assertEquals(PlayerListPlacement.BESIDE, PlayerListPlacement.of(foldIsVertical = true, halfOpened = true, windowHeightDp = 883f))
    }

    @Test
    fun `a flip phone held sideways keeps the phone's player`() {
        assertEquals(PlayerListPlacement.NONE, PlayerListPlacement.of(foldIsVertical = true, halfOpened = false, windowHeightDp = 411f))
        assertEquals(PlayerListPlacement.NONE, PlayerListPlacement.of(foldIsVertical = true, halfOpened = true, windowHeightDp = 411f))
    }

    @Test
    fun `half open with the fold across (tabletop, Flex Mode), the lists go below the player`() {
        assertEquals(PlayerListPlacement.BELOW, PlayerListPlacement.of(foldIsVertical = false, halfOpened = true, windowHeightDp = 851f))
        assertEquals(PlayerListPlacement.BELOW, PlayerListPlacement.of(foldIsVertical = false, halfOpened = true, windowHeightDp = 1005f))
    }

    @Test
    fun `flat with the fold across, the player is alone`() {
        assertEquals(PlayerListPlacement.NONE, PlayerListPlacement.of(foldIsVertical = false, halfOpened = false, windowHeightDp = 1005f))
    }

    @Test
    fun `no fold (folded, a phone, a tablet), the player is alone`() {
        assertEquals(PlayerListPlacement.NONE, PlayerListPlacement.of(foldIsVertical = null, halfOpened = false, windowHeightDp = 900f))
    }

    @Test
    fun `above the lists, the player goes side by side only with the width for it`() {
        assertTrue(PlayerListPlacement.playerSideBySide(PlayerListPlacement.BELOW, playerWidthDp = 883f, windowHeightDp = 851f)) // Pixel Fold
        assertFalse(PlayerListPlacement.playerSideBySide(PlayerListPlacement.BELOW, playerWidthDp = 411f, windowHeightDp = 1005f)) // Z Flip
    }

    @Test
    fun `beside the lists, the player always stacks`() {
        assertFalse(PlayerListPlacement.playerSideBySide(PlayerListPlacement.BESIDE, playerWidthDp = 883f, windowHeightDp = 851f))
    }

    @Test
    fun `alone, the player goes side by side on a phone in landscape`() {
        assertTrue(PlayerListPlacement.playerSideBySide(PlayerListPlacement.NONE, playerWidthDp = 914f, windowHeightDp = 411f))
        assertTrue(PlayerListPlacement.playerSideBySide(PlayerListPlacement.NONE, playerWidthDp = 640f, windowHeightDp = 360f)) // small phone
        assertTrue(PlayerListPlacement.playerSideBySide(PlayerListPlacement.NONE, playerWidthDp = 1076f, windowHeightDp = 484f)) // smallest display size
        assertTrue(PlayerListPlacement.playerSideBySide(PlayerListPlacement.NONE, playerWidthDp = 1005f, windowHeightDp = 411f)) // Z Flip
    }

    @Test
    fun `alone, the player stacks in portrait, on a tablet and in a short, narrow split screen`() {
        assertFalse(PlayerListPlacement.playerSideBySide(PlayerListPlacement.NONE, playerWidthDp = 411f, windowHeightDp = 914f))
        assertFalse(PlayerListPlacement.playerSideBySide(PlayerListPlacement.NONE, playerWidthDp = 1280f, windowHeightDp = 800f))
        assertFalse(PlayerListPlacement.playerSideBySide(PlayerListPlacement.NONE, playerWidthDp = 960f, windowHeightDp = 600f)) // small tablet
        assertFalse(PlayerListPlacement.playerSideBySide(PlayerListPlacement.NONE, playerWidthDp = 411f, windowHeightDp = 440f))
    }
}
