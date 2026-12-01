package dev.nightjar.mast.app.wiring.capabilities

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.watchdog.BridgeLinkCheck
import org.junit.Test

/**
 * The bridge link check of the enforcement module keeps its own list of the capabilities that only
 * the bridge gives, because the enforcement module cannot import the app. The control mechanisms of
 * the app say the same thing when they wait for the bridge. The two must agree.
 */
class BridgeCapabilityAgreementTest {
    private val bridgeDown = ControlFacts(
        rootGranted = true,
        bridge = BridgeAvailabilityState.CONNECTING,
        hookLoaded = false,
        brokenBinderMethods = emptySet(),
        profile = ControlProfileFacts(writableSettings = 2, liveWritableSettings = 1, backupPartitions = 2),
        sdkInt = 35,
    )

    private val mechanisms: List<ControlMechanism> = listOf(
        RootBinderControls,
        BridgeWriterControls,
        ModemRestartControls,
        NvLocationControls,
        ModemConfigControls,
        BridgeFirewallControls(bound = true),
    )

    @Test
    fun everyControlThatWaitsForTheBridgeIsInTheLinkCheckList() {
        val waiting: Set<CapabilityId> = mechanisms
            .flatMap { it.claims(bridgeDown).entries }
            .filter { it.value.reasonKey == ControlReasons.BRIDGE_NOT_CONNECTED }
            .map { it.key }
            .toSet()

        assertThat(waiting).isNotEmpty()
        assertThat(BridgeLinkCheck.BRIDGE_CAPABILITIES).containsAtLeastElementsIn(waiting)
    }

    @Test
    fun theLinkCheckListHoldsOnlyControlsThatWaitForTheBridgeAndTheEfsRead() {
        val waiting: Set<CapabilityId> = mechanisms
            .flatMap { it.claims(bridgeDown).entries }
            .filter { it.value.reasonKey == ControlReasons.BRIDGE_NOT_CONNECTED }
            .map { it.key }
            .toSet()

        // The EFS read is an observation, not a control, so no control mechanism claims it.
        assertThat(BridgeLinkCheck.BRIDGE_CAPABILITIES - waiting).containsExactly(CapabilityId("obs.efs.read"))
    }
}
