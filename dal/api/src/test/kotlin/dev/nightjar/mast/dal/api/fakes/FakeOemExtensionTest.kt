package dev.nightjar.mast.dal.api.fakes

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeOemExtensionTest {
    private val profile = DeviceProfileView("test_profile", "TestMaker", "Test Model", "testdevice", 35)
    private val ctx = ProbeContext(installLevel = InstallLevel.L3, sims = emptyList(), profile = profile)

    @Test
    fun matchesOnlyTheConfiguredProfiles() {
        val extension = FakeOemExtension(matchingProfileIds = setOf("test_profile"))
        assertThat(extension.matches(profile)).isTrue()
        assertThat(extension.matches(profile.copy(profileId = "other"))).isFalse()
        assertThat(extension.callLog.callsTo("matches")).hasSize(2)
    }

    @Test
    fun eventsEmitScriptedThenAppendedInOrderForEveryCollector() = runTest {
        val extension = FakeOemExtension(events = listOf(NormalizedEvent(seq = 1L), NormalizedEvent(seq = 2L)))
        extension.events().test {
            assertThat(awaitItem().seq).isEqualTo(1L)
            assertThat(awaitItem().seq).isEqualTo(2L)
            extension.append(NormalizedEvent(seq = 3L))
            assertThat(awaitItem().seq).isEqualTo(3L)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        extension.events().test {
            assertThat(listOf(awaitItem().seq, awaitItem().seq, awaitItem().seq)).containsExactly(1L, 2L, 3L).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun probeActionsAndUiIdsAreReturnedAndRecorded() = runTest {
        val id = CapabilityId("oem.test.signal")
        val available = Availability(AvailabilityStatus.AVAILABLE, "reason_ok", null, AvailabilityConfidence.DECLARED)
        val action = object : Plugin {
            override val meta: PluginMeta = fakeMeta("test_action")
        }
        val extension = FakeOemExtension(
            probeResult = mapOf(id to available),
            actions = listOf(action),
            uiContributionIds = setOf("test_card"),
        )
        assertThat(extension.probe(ctx)).containsExactly(id, available)
        assertThat(extension.actions()).containsExactly(action)
        assertThat(extension.uiContributionIds()).containsExactly("test_card")
        assertThat(extension.callLog.methods()).containsExactly("probe", "actions", "uiContributionIds").inOrder()
    }

    @Test
    fun probeFaultThrows() = runTest {
        val extension = FakeOemExtension()
        extension.faults.failNext("probe", FakeFault.Unavailable)
        assertFailsWith<FakeFaultException> { extension.probe(ctx) }
        assertThat(extension.probe(ctx)).isEmpty()
    }
}
