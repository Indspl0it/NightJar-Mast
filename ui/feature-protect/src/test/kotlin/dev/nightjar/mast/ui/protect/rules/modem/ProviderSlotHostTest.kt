package dev.nightjar.mast.ui.protect.rules.modem

import androidx.compose.runtime.Composable
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test

class ProviderSlotHostTest {
    private class Provider(
        override val id: String,
        override val priority: Int,
        override val slot: StateSlotKey = StateSlotKey.RULES_MODEM_BANNER,
    ) : StateSlotProvider {
        override val visible: Flow<Boolean> = flowOf(true)

        @Composable
        override fun Content() = Unit
    }

    private val low = Provider("low", 1)
    private val high = Provider("high", 5)
    private val other = Provider("other", 9, StateSlotKey.HEALTH_BANNER)

    @Test
    fun `highest visible provider in the slot wins`() {
        val all = listOf(low, high, other)
        assertThat(pickSlotProvider(StateSlotKey.RULES_MODEM_BANNER, all) { SlotVisibility.SHOWN }).isEqualTo(high)
        val picked = pickSlotProvider(StateSlotKey.RULES_MODEM_BANNER, all) {
            if (it == high) SlotVisibility.HIDDEN else SlotVisibility.SHOWN
        }
        assertThat(picked).isEqualTo(low)
    }

    @Test
    fun `a provider without a value or with a failure is hidden`() {
        assertThat(pickSlotProvider(StateSlotKey.RULES_MODEM_BANNER, listOf(low)) { SlotVisibility.NOT_YET }).isNull()
        assertThat(pickSlotProvider(StateSlotKey.RULES_MODEM_BANNER, listOf(low)) { SlotVisibility.FAILED }).isNull()
    }

    @Test
    fun `a repeated ID is used once`() {
        assertThat(slotProviders(StateSlotKey.RULES_MODEM_BANNER, listOf(low, Provider("low", 3)))).hasSize(1)
    }
}
