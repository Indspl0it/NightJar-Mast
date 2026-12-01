package dev.nightjar.mast.store.export.html

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** The device model of the summary: a short plain name, never an identifier. */
class SummaryDeviceModelTest {

    private fun modelOf(name: String?) =
        SummaryModelBuilder.build(records = emptyList(), createdMs = 0L, deviceModel = name).deviceModel

    @Test
    fun aPlainModelNameStays() {
        assertEquals("CPH2649", modelOf("CPH2649"))
        assertEquals("Pixel 9 Pro", modelOf("  Pixel 9 Pro "))
    }

    @Test
    fun noModelStaysNull() {
        assertNull(modelOf(null))
        assertNull(modelOf("  "))
    }

    @Test
    fun aNameWithAnIdentifierOrOddCharactersIsLeftOut() {
        assertNull(modelOf("Phone 001010000000001"))
        assertNull(modelOf("Phone <b>"))
        assertNull(modelOf("Phone\nname"))
        assertNull(modelOf("x".repeat(65)))
    }
}
