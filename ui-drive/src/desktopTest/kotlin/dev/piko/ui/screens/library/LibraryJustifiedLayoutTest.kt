package dev.piko.ui.screens.library

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LibraryJustifiedLayoutTest {

    @Test
    fun portraitUniformGridPacksCompactSixColumnsOnDesktop() {
        val items = (1..12).map { "p$it" }
        val rows = packUniformGridRows(
            items = items,
            availableWidthDp = 1200f,
            minColumnWidthDp = 168f,
            spacingDp = 16f,
            aspectRatio = UNIFORM_PORTRAIT_ASPECT_RATIO,
            minColumns = 2,
        )

        assertEquals(2, rows.size)
        assertEquals(6, rows[0].totalColumns)
        assertEquals(6, rows[0].items.size)
        val totalWidth = rows[0].columnWidthDp * 6 + 16f * 5
        assertTrue(abs(totalWidth - 1200f) < 0.5f, "Expected flush 1200dp width, got $totalWidth")
        assertTrue(abs(rows[0].artworkHeightDp - rows[0].columnWidthDp * 1.5f) < 0.5f)
    }

    @Test
    fun landscapeUniformGridPacksBalancedFourColumnsOnDesktop() {
        val items = (1..8).map { "l$it" }
        val rows = packUniformGridRows(
            items = items,
            availableWidthDp = 1200f,
            minColumnWidthDp = 240f,
            spacingDp = 16f,
            aspectRatio = UNIFORM_LANDSCAPE_ASPECT_RATIO,
            minColumns = 1,
        )

        assertEquals(2, rows.size)
        assertEquals(4, rows[0].totalColumns)
        assertEquals(4, rows[0].items.size)
        val colWidth = rows[0].columnWidthDp
        val height = rows[0].artworkHeightDp
        assertTrue(colWidth in 240f..310f, "Landscape card width should stay balanced, got $colWidth")
        assertTrue(abs(colWidth / height - 1.5f) < 0.02f, "Landscape card ratio should be 3:2")
    }

    @Test
    fun portraitAndLandscapeHaveComparableVisualArea() {
        val portraitRow = packUniformGridRows(
            items = listOf("p1"),
            availableWidthDp = 1200f,
            minColumnWidthDp = 168f,
            spacingDp = 16f,
            aspectRatio = UNIFORM_PORTRAIT_ASPECT_RATIO,
            minColumns = 2,
        ).single()
        val landscapeRow = packUniformGridRows(
            items = listOf("l1"),
            availableWidthDp = 1200f,
            minColumnWidthDp = 240f,
            spacingDp = 16f,
            aspectRatio = UNIFORM_LANDSCAPE_ASPECT_RATIO,
            minColumns = 1,
        ).single()

        val portraitArea = portraitRow.columnWidthDp * portraitRow.artworkHeightDp
        val landscapeArea = landscapeRow.columnWidthDp * landscapeRow.artworkHeightDp
        val areaRatio = landscapeArea / portraitArea
        assertTrue(areaRatio in 0.85f..1.25f, "Expected balanced visual area, got ratio=$areaRatio")
    }

    @Test
    fun narrowMobileUsesTwoPortraitColumnsAndCleanLandscapeColumns() {
        val portraitRows = packUniformGridRows(
            items = listOf("p1", "p2", "p3"),
            availableWidthDp = 340f,
            minColumnWidthDp = 140f,
            spacingDp = 12f,
            aspectRatio = UNIFORM_PORTRAIT_ASPECT_RATIO,
            minColumns = 2,
        )
        assertEquals(2, portraitRows[0].totalColumns)
        assertEquals(2, portraitRows[0].items.size)
        assertEquals(1, portraitRows[1].items.size)

        val landscapeRows = packUniformGridRows(
            items = listOf("l1", "l2"),
            availableWidthDp = 340f,
            minColumnWidthDp = 180f,
            spacingDp = 12f,
            aspectRatio = UNIFORM_LANDSCAPE_ASPECT_RATIO,
            minColumns = 1,
        )
        assertEquals(1, landscapeRows[0].totalColumns)
        assertTrue(abs(landscapeRows[0].columnWidthDp - 340f) < 0.5f)
    }
}
