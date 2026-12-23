package dev.piko.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeHomeNavigationTest {
    @Test fun compactPortraitOnly() {
        assertTrue(nativeHomeFits(390f, 844f, 1f))
        assertTrue(nativeHomeFits(320f, 568f, 1f))
        assertFalse(nativeHomeFits(844f, 390f, 1f))
        assertFalse(nativeHomeFits(620f, 900f, 1f))
        assertFalse(nativeHomeFits(540f, 500f, 1f))
        assertFalse(nativeHomeFits(360f, 470f, 1f))
        assertFalse(nativeHomeFits(390f, 844f, 1.5f))
    }

    @Test fun hideForNestedRoutesSelectionPlayerAndKeyboard() {
        assertTrue(showNativeHomeBar(true, false, false, 0))
        assertFalse(showNativeHomeBar(false, false, false, 0))
        assertFalse(showNativeHomeBar(true, true, false, 0))
        assertFalse(showNativeHomeBar(true, false, true, 0))
        assertFalse(showNativeHomeBar(true, false, false, 260))
    }

    @Test fun badgeMatchesTheMaterialBar() {
        assertEquals("", transferBadge(-1, false))
        assertEquals("", transferBadge(0, false))
        assertEquals("1", transferBadge(1, false))
        assertEquals("99", transferBadge(99, false))
        assertEquals("99+", transferBadge(100, false))
        assertEquals("", transferBadge(100, true))
    }
}
