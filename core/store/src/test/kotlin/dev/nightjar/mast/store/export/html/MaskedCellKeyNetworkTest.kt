package dev.nightjar.mast.store.export.html

import dev.nightjar.mast.store.export.redact.MASK
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The summary reads the network from the cell key that the default redaction masked. */
class MaskedCellKeyNetworkTest {
    @Test
    fun aMaskedKeyStillGivesTheNetworkTypeAndThePlmn() {
        val plain = SummaryModelBuilder.network("lte:001-01:1001:100200345")
        val masked = SummaryModelBuilder.network("lte:001-01:1001:${MASK}45")
        assertNotNull(plain.level)
        assertEquals(plain, masked)
        assertEquals("001-01", masked.plmn)
    }

    @Test
    fun aMaskedKeyWithAThreeDigitMncKeepsItsPlmn() {
        val masked = SummaryModelBuilder.network("nr:001-001:102:${MASK}40")
        assertEquals("001-001", masked.plmn)
        assertNotNull(masked.level)
    }

    @Test
    fun textThatIsNotACellKeyGivesNothing() {
        assertEquals(NetworkLabel(null, null), SummaryModelBuilder.network("lte:001-01:1001:${MASK}4567"))
        assertEquals(NetworkLabel(null, null), SummaryModelBuilder.network("wifi:001-01:1001:${MASK}45"))
        assertEquals(NetworkLabel(null, null), SummaryModelBuilder.network(null))
        assertNull(SummaryModelBuilder.network("cell-a").plmn)
    }
}
