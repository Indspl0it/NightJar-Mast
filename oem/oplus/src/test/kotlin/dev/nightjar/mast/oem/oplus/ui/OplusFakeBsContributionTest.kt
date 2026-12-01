package dev.nightjar.mast.oem.oplus.ui

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.ui.UiContributionSlot
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsListState
import dev.nightjar.mast.oem.oplus.fakebs.LiveEntries
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Test

class OplusFakeBsContributionTest {
    private val extension = OplusExtension(profiles = null, hooks = null, hookEvents = null, elapsedNanos = { 0L })

    @Test
    fun `the card sits in the Health slot between the LSPosed card and the OPLUS extras card`() {
        val contribution = OplusFakeBsContribution(extension, feed = null)

        assertThat(contribution.slot).isEqualTo(UiContributionSlot.HEALTH_BELOW_SIM)
        assertThat(contribution.meta.id).isEqualTo(OplusFakeBsContribution.CONTRIBUTION_ID)
        assertThat(contribution.meta.requires).isEmpty()
        assertThat(contribution.order).isGreaterThan(100)
        assertThat(contribution.order).isLessThan(OPLUS_EXTRAS_ORDER)
    }

    @Test
    fun `a state of the feed gives the ready card with the clock and zone of the read`() = runTest {
        val state = FakeBsListState(emptyList(), LiveEntries.AVAILABLE, unreadable = 0, truncated = false)

        val ui = flowOf(state).toCardUi { 1_800_000_000_000L }.toList().single()

        val ready = ui as FakeBsCardUi.Ready
        assertThat(ready.nowMs).isEqualTo(1_800_000_000_000L)
        assertThat(ready.model.isEmpty).isTrue()
    }

    @Test
    fun `a failed read gives the failed card and does not end the collector with an error`() = runTest {
        val states = flow<FakeBsListState> { throw IllegalStateException("The store read failed.") }

        val ui = states.toCardUi { 0L }.toList()

        assertThat(ui).containsExactly(FakeBsCardUi.Failed)
    }

    @Test
    fun `a network type has a chip only when it has a digit`() {
        assertThat(chartNetwork(NetType.NET_TYPE_GSM)?.name).isEqualTo("TwoG")
        assertThat(chartNetwork(NetType.NET_TYPE_UMTS)?.name).isEqualTo("ThreeG")
        assertThat(chartNetwork(NetType.NET_TYPE_LTE)?.name).isEqualTo("FourG")
        assertThat(chartNetwork(NetType.NET_TYPE_NR_SA)?.name).isEqualTo("FiveG")
        assertThat(chartNetwork(NetType.NET_TYPE_NR_NSA)?.name).isEqualTo("FiveG")
        assertThat(chartNetwork(NetType.NET_TYPE_IWLAN)).isNull()
        assertThat(chartNetwork(NetType.NET_TYPE_UNSPECIFIED)).isNull()
        assertThat(chartNetwork(null)).isNull()
    }

    private companion object {
        /** The order of the OPLUS extras card. */
        const val OPLUS_EXTRAS_ORDER = 200
    }
}
