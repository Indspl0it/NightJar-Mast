package dev.nightjar.mast.policy.reconcile.diff

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test

class UserChangeLedgerTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    @Test
    fun `a level change that was made before the pass ends with the pass`() {
        val ledger = UserChangeLedger()
        ledger.markSim(sim0)
        val start = ledger.beginPass()

        ledger.endPass(sim0, start)

        assertThat(ledger.isUserChange("block_2g", sim0)).isFalse()
    }

    @Test
    fun `a level change that was made during the pass survives the end of that pass`() {
        val ledger = UserChangeLedger()
        val start = ledger.beginPass()
        // The user changes the level while the pass runs.
        ledger.markSim(sim0)

        ledger.endPass(sim0, start)

        assertThat(ledger.isUserChange("block_2g", sim0)).isTrue()
        // The next pass applies it and clears it.
        ledger.endPass(sim0, ledger.beginPass())
        assertThat(ledger.isUserChange("block_2g", sim0)).isFalse()
    }

    @Test
    fun `a second mark after the first pass started keeps the change for the next pass`() {
        val ledger = UserChangeLedger()
        // Mark first, then the pass starts, then the write ends and the mark is made again.
        ledger.markSim(sim0)
        val start = ledger.beginPass()
        ledger.markSim(sim0)

        ledger.endPass(sim0, start)

        assertThat(ledger.isUserChange("volte", sim0)).isTrue()
    }

    @Test
    fun `the end of a pass of one SIM leaves the mark of another SIM`() {
        val ledger = UserChangeLedger()
        ledger.markSim(sim0)
        ledger.markSim(sim1)

        ledger.endPass(sim0, ledger.beginPass())

        assertThat(ledger.isUserChange("block_2g", sim0)).isFalse()
        assertThat(ledger.isUserChange("block_2g", sim1)).isTrue()
    }

    @Test
    fun `a feature mark ends only when the change is applied`() {
        val ledger = UserChangeLedger()
        ledger.markFeature("block_2g", sim0)

        ledger.endPass(sim0, ledger.beginPass())
        assertThat(ledger.isUserChange("block_2g", sim0)).isTrue()

        ledger.settle("block_2g", sim0)
        assertThat(ledger.isUserChange("block_2g", sim0)).isFalse()
    }
}
