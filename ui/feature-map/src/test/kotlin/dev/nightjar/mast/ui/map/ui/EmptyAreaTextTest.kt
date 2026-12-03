package dev.nightjar.mast.ui.map.ui

import dev.nightjar.mast.ui.map.basemap.EmptyAreaReason
import org.junit.Test
import kotlin.test.assertEquals

class EmptyAreaTextTest {
    @Test
    fun everyReasonHasItsOwnLineSoNoStateShowsAnotherStatesText() {
        val lines = EmptyAreaReason.entries.map { emptyAreaText(it) }
        assertEquals(EmptyAreaReason.entries.size, lines.toSet().size)
    }
}
