package dev.nightjar.mast.app.wiring.detectioninputs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierApp
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierInventory
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.PrivilegeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.Source
import okio.ByteString
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarrierPrivilegeInputTest {

    private val hash = "ab".repeat(32)

    private fun app(
        name: String = "com.example.carrier",
        slot: Int = 0,
        cert: String? = hash,
        source: PrivilegeSource = PrivilegeSource.SIM_RULES,
    ) = CarrierApp(name, slot, cert, source, newlyPrivileged = false)

    @Test
    fun theEventCarriesThePackageSignerSourceAndSim() {
        val event = CarrierPrivilegeInput.event(
            app(slot = 1, source = PrivilegeSource.CARRIER_CONFIG),
            CarrierPrivilegeInput.SignerFacts(aospTestKey = true, readPrivilegedPhoneState = true),
            seq = 5, wallMs = 10, elapsedNs = 20,
        )
        val body = event.carrier_privilege_observed!!

        assertThat(event.sim).isEqualTo(1)
        assertThat(event.source).isEqualTo(Source.SOURCE_APP)
        assertThat(body.package_).isEqualTo("com.example.carrier")
        assertThat(body.signer_sha256.size).isEqualTo(32)
        assertThat(body.rule_source).isEqualTo(CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_CARRIER_CONFIG)
        assertThat(body.aosp_test_key).isTrue()
        assertThat(body.read_privileged_phone_state).isTrue()
        assertThat(body.unknown_signer).isFalse()
    }

    @Test
    fun noFactsMeansNoTestKeyAndNoPermission() {
        val body = CarrierPrivilegeInput.event(app(), null, 1, 1, 1).carrier_privilege_observed!!

        assertThat(body.aosp_test_key).isFalse()
        assertThat(body.read_privileged_phone_state).isFalse()
    }

    @Test
    fun aBadHashGivesNoSignerBytes() {
        assertThat(CarrierPrivilegeInput.signerBytes(null)).isEqualTo(ByteString.EMPTY)
        assertThat(CarrierPrivilegeInput.signerBytes("abc")).isEqualTo(ByteString.EMPTY)
        assertThat(CarrierPrivilegeInput.signerBytes("zz".repeat(32))).isEqualTo(ByteString.EMPTY)
        assertThat(CarrierPrivilegeInput.signerBytes("AB:".repeat(31) + "AB").size).isEqualTo(32)
    }

    @Test
    fun theUnknownSourceIsUnspecified() {
        assertThat(CarrierPrivilegeInput.ruleSourceOf(PrivilegeSource.UNKNOWN))
            .isEqualTo(CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_UNSPECIFIED)
        assertThat(CarrierPrivilegeInput.ruleSourceOf(PrivilegeSource.SIM_RULES))
            .isEqualTo(CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_UICC_ARA)
    }

    @Test
    fun anAppIsPublishedOnceUntilItChanges() {
        val first = CarrierPrivilegeInput.diff(CarrierInventory(listOf(app()), complete = true), emptySet())
        assertThat(first.first).hasSize(1)

        val same = CarrierPrivilegeInput.diff(CarrierInventory(listOf(app()), complete = true), first.second)
        assertThat(same.first).isEmpty()

        val newSigner = CarrierPrivilegeInput.diff(CarrierInventory(listOf(app(cert = "cd".repeat(32))), complete = true), same.second)
        assertThat(newSigner.first).hasSize(1)
    }

    @Test
    fun aCompleteInventoryForgetsGoneAppsAndAnIncompleteOneKeepsThem() {
        val start = CarrierPrivilegeInput.diff(CarrierInventory(listOf(app()), complete = true), emptySet()).second

        val incomplete = CarrierPrivilegeInput.diff(CarrierInventory(emptyList(), complete = false), start)
        assertThat(incomplete.second).isEqualTo(start)

        val complete = CarrierPrivilegeInput.diff(CarrierInventory(emptyList(), complete = true), start)
        assertThat(complete.second).isEmpty()

        // Back again after a complete inventory without it: published again.
        assertThat(CarrierPrivilegeInput.diff(CarrierInventory(listOf(app()), complete = true), complete.second).first).hasSize(1)
    }

    @Test
    fun theMemoryIsBounded() {
        val many = (0 until CarrierPrivilegeInput.MAX_KEPT + 10).map { app(name = "com.example.app$it") }
        val (_, kept) = CarrierPrivilegeInput.diff(CarrierInventory(many, complete = false), emptySet())

        assertThat(kept).hasSize(CarrierPrivilegeInput.MAX_KEPT)
    }

    @Test
    fun theFlowPublishesNewAppsWithRisingSequenceAndSurvivesFailures() = runTest {
        val state = MutableStateFlow<CarrierInventory?>(null)
        var refreshes = 0
        val events = CarrierPrivilegeInput.events(
            inventory = state,
            refresh = {
                refreshes++
                state.value = CarrierInventory(listOf(app(), app(name = "com.example.other", slot = 1)), complete = true)
                error("a failing refresh is skipped")
            },
            signer = { error("a failing signer read gives no facts") },
            wallMs = { 1_000L },
            elapsedNs = { 2L },
            refreshOn = flowOf(Unit),
        ).take(2).toList()

        assertThat(refreshes).isAtLeast(1)
        assertThat(events.map { it.carrier_privilege_observed!!.package_ })
            .containsExactly("com.example.carrier", "com.example.other")
        assertThat(events[1].seq).isGreaterThan(events[0].seq)
        assertThat(events.all { !it.carrier_privilege_observed!!.aosp_test_key }).isTrue()
    }

    @Test
    fun theInventoryRunsAtEachEventAndNeverOnATimer() = runTest {
        val trigger = MutableSharedFlow<Unit>()
        var refreshes = 0
        val job = launch {
            CarrierPrivilegeInput.events(
                inventory = MutableStateFlow<CarrierInventory?>(null),
                refresh = { refreshes++ },
                signer = { null },
                wallMs = { 1_000L },
                elapsedNs = { 2L },
                refreshOn = trigger,
            ).collect { }
        }
        runCurrent()
        assertThat(refreshes).isEqualTo(0)

        // Time alone never runs it.
        advanceTimeBy(24L * 60 * 60 * 1_000)
        runCurrent()
        assertThat(refreshes).isEqualTo(0)

        trigger.emit(Unit)
        runCurrent()
        assertThat(refreshes).isEqualTo(1)
        trigger.emit(Unit)
        runCurrent()
        assertThat(refreshes).isEqualTo(2)
        job.cancel()
    }

    @Test
    fun theSummaryLineHasCountsOnly() {
        val two = CarrierInventory(listOf(app(), app(name = "com.example.other", slot = 1)), complete = true)

        assertThat(CarrierPrivilegeInput.summaryLine(two, published = 2))
            .isEqualTo("The carrier privilege inventory has 2 privileged app entries on 2 SIMs, complete, 2 published.")
        assertThat(CarrierPrivilegeInput.summaryLine(CarrierInventory(emptyList(), complete = false), published = 0))
            .isEqualTo("The carrier privilege inventory has 0 privileged app entries on 0 SIMs, incomplete, 0 published.")
        // Two apps on the same SIM count one SIM.
        val sameSim = CarrierInventory(listOf(app(), app(name = "com.example.other")), complete = true)
        assertThat(CarrierPrivilegeInput.summaryLine(sameSim, published = 0)).contains("on 1 SIMs")
    }

    @Test
    fun anInventoryWithNoPrivilegedAppIsLoggedAndPublishesNothing() = runTest {
        val lines = mutableListOf<String>()
        val previous = NjLog.sink
        NjLog.sink = NjLog.Sink { _, _, message -> synchronized(lines) { lines += message } }
        try {
            val state = MutableStateFlow<CarrierInventory?>(null)
            val received = mutableListOf<Any>()
            val job = launch {
                CarrierPrivilegeInput.events(
                    inventory = state,
                    refresh = { state.value = CarrierInventory(emptyList(), complete = true) },
                    signer = { null },
                    wallMs = { 1_000L },
                    elapsedNs = { 2L },
                    refreshOn = flowOf(Unit),
                ).collect { received += it }
            }
            runCurrent()
            job.cancel()

            assertThat(received).isEmpty()
            synchronized(lines) {
                assertThat(lines.any { it.contains("0 privileged app entries") && it.contains("complete") }).isTrue()
            }
        } finally {
            NjLog.sink = previous
        }
    }

    @Test
    fun bytesThatAreNotACertificateAreNoTestKey() {
        assertThat(CarrierPrivilegeInput.isAospTestKey(byteArrayOf(1, 2, 3))).isFalse()
    }
}
