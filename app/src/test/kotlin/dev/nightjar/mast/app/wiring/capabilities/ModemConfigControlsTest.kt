package dev.nightjar.mast.app.wiring.capabilities

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.enforcement.ModemConfigWiringModule
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.actions.pdc_mcfg_selection.PdcMcfgSelectionAction
import org.junit.Test

class ModemConfigControlsTest {

    private val select = CapabilityId("ctl.pdc.select")

    private fun facts(root: Boolean = true, bridge: BridgeAvailabilityState = BridgeAvailabilityState.UP) =
        ControlFacts(root, bridge, false, emptySet(), ControlProfileFacts.NONE, 35)

    @Test
    fun theSelectionNeedsRootAndAConnectedBridge() {
        assertThat(ModemConfigControls.claims(facts(root = false))[select]).isEqualTo(ControlClaims.NEEDS_ROOT)
        assertThat(ModemConfigControls.claims(facts(bridge = BridgeAvailabilityState.CONNECTING))[select])
            .isEqualTo(ControlClaims.waiting(ControlReasons.BRIDGE_NOT_CONNECTED))
        assertThat(ModemConfigControls.claims(facts())[select]).isEqualTo(ControlClaims.AVAILABLE)
        assertThat(ModemConfigControls.claims(facts(bridge = BridgeAvailabilityState.NO_DIAG))[select])
            .isEqualTo(ControlClaims.AVAILABLE)
    }

    @Test
    fun theEncodingSelectsTheStockConfigurationForOff() {
        val encoding = ModemConfigWiringModule.pdcMcfgSelectionEncoding()
        assertThat(encoding.encode("off")).isEqualTo(PdcMcfgSelectionAction.STOCK)
        assertThat(encoding.encode("mode:cfg_0a0b")).isEqualTo("0a0b")
        assertThat(encoding.encode("on")).isNull()
    }
}
