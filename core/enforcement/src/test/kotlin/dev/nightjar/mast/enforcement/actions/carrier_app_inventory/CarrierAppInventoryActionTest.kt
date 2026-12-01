package dev.nightjar.mast.enforcement.actions.carrier_app_inventory

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import kotlinx.coroutines.test.runTest
import org.junit.Test

class CarrierAppInventoryActionTest {
    private class FakeDevice : CarrierAppDevice {
        var subs: Map<Int, Int>? = mapOf(0 to 11, 1 to 12)
        var fingerprint = "build/1"
        val apps = mutableListOf(
            InstalledApp(CARRIER_A, listOf(CERT_A)),
            InstalledApp(CARRIER_B, listOf(CERT_B)),
            InstalledApp(IMS, listOf(CERT_B)),
            InstalledApp(PLAIN, listOf("CC")),
        )

        /** package@slot that have privileges. */
        val privileged = mutableSetOf("$CARRIER_A@0", "$CARRIER_B@1", "$IMS@0")
        val unknownChecks = mutableSetOf<String>()
        val configCerts = mutableMapOf<Int, Set<String>?>(0 to setOf(CERT_A), 1 to emptySet())
        val states = mutableMapOf<String, AppState>()
        val failChange = mutableSetOf<String>()
        val changes = mutableListOf<String>()
        var checks = 0

        override suspend fun subscriptions(): Map<Int, Int>? = subs

        override suspend fun buildFingerprint(): String = fingerprint

        override suspend fun installedApps(): List<InstalledApp> = apps.toList()

        override suspend fun hasCarrierPrivileges(slot: Int, packageName: String): Boolean? {
            checks++
            if ("$packageName@$slot" in unknownChecks) return null
            return "$packageName@$slot" in privileged
        }

        override suspend fun carrierConfigCertificates(slot: Int): Set<String>? = configCerts[slot]

        /** The number of next app state reads that get no answer. */
        var failStateReads = 0

        override suspend fun appState(packageName: String): AppState? {
            if (failStateReads > 0) {
                failStateReads -= 1
                return null
            }
            return if (apps.none { it.packageName == packageName }) AppState.NOT_INSTALLED else states[packageName] ?: AppState.ENABLED
        }

        override suspend fun setAppEnabled(packageName: String, enabled: Boolean): PackageChange {
            changes += "${if (enabled) "enable" else "disable"}:$packageName"
            if (packageName in failChange) return PackageChange.FAILED
            states[packageName] = if (enabled) AppState.ENABLED else AppState.DISABLED
            return PackageChange.DONE
        }
    }

    private val device = FakeDevice()
    private val store = InMemoryActionMemoryStore(CarrierAppMemory())
    private val action = CarrierAppInventoryAction(device, store)
    private val target = CarrierAppInventoryAction.target()

    /** The canonical value of [names]. */
    private fun value(vararg names: String) = CarrierApps.valueOf(names.toSet())

    /** [text] as lower-case hex of its UTF-8 bytes, without the canonical checks. */
    private fun hex(text: String) = text.toByteArray().joinToString("") { "%02x".format(it) }

    private fun plan(from: String, to: String) = Plan(target, from, false, to, CarrierAppInventoryAction.MECHANISM)

    private fun record(prev: String, new: String, state: JournalState = JournalState.COMMITTED) = JournalRecord(
        txnId = TxnId(1),
        featureId = CarrierAppInventoryAction.FEATURE_ID,
        actionId = CarrierAppInventoryAction.FEATURE_ID,
        mechanism = CarrierAppInventoryAction.MECHANISM,
        target = "carrier_app_inventory",
        sim = SimSlot.DEVICE,
        prevValue = prev,
        newValue = new,
        state = state,
        committedMs = if (state == JournalState.COMMITTED) 2_000L else null,
        revertedMs = if (state == JournalState.REVERTED) 3_000L else null,
        abortReason = if (state == JournalState.ABORTED) "test" else null,
        trigger = "user",
        begunMs = 1_000,
    )

    @Test
    fun `the inventory lists each privileged app with its SIM, certificate and source`() = runTest {
        assertThat(action.observe(target).value).isEqualTo(CarrierApps.NONE)

        val apps = action.inventory.value!!.apps
        assertThat(apps.map { it.packageName to it.slot }).containsExactly(CARRIER_A to 0, IMS to 0, CARRIER_B to 1).inOrder()
        val a = apps.first { it.packageName == CARRIER_A }
        assertThat(a.certSha256).isEqualTo(CERT_A)
        assertThat(a.source).isEqualTo(PrivilegeSource.CARRIER_CONFIG)
        assertThat(apps.first { it.packageName == CARRIER_B }.source).isEqualTo(PrivilegeSource.SIM_RULES)
        assertThat(apps.none { it.newlyPrivileged }).isTrue()
        assertThat(action.inventory.value!!.complete).isTrue()
    }

    @Test
    fun `an unreadable carrier configuration gives an unknown source`() = runTest {
        device.configCerts[0] = null
        action.observe(target)

        assertThat(action.inventory.value!!.apps.first { it.packageName == CARRIER_A }.source).isEqualTo(PrivilegeSource.UNKNOWN)
    }

    @Test
    fun `the inventory runs again only after a SIM, build or package change and flags new apps`() = runTest {
        action.observe(target)
        val first = device.checks
        action.observe(target)
        assertThat(device.checks).isEqualTo(first)

        // A new SIM in slot 1 gives the plain app privileges.
        device.subs = mapOf(0 to 11, 1 to 99)
        device.privileged += "$PLAIN@1"
        action.observe(target)

        val plain = action.inventory.value!!.apps.single { it.packageName == PLAIN }
        assertThat(plain.newlyPrivileged).isTrue()
        assertThat(action.inventory.value!!.apps.first { it.packageName == CARRIER_A }.newlyPrivileged).isFalse()

        device.fingerprint = "build/2"
        val beforeOta = device.checks
        action.observe(target)
        assertThat(device.checks).isGreaterThan(beforeOta)
        assertThat(action.inventory.value!!.apps.none { it.newlyPrivileged }).isTrue()
    }

    @Test
    fun `an unanswered check marks the inventory incomplete`() = runTest {
        device.unknownChecks += "$CARRIER_B@1"
        action.observe(target)

        assertThat(action.inventory.value!!.complete).isFalse()
        assertThat(action.inventory.value!!.packages).doesNotContain(CARRIER_B)
    }

    @Test
    fun `an incomplete inventory runs again on a carrier privilege event, not on a reconcile pass`() = runTest {
        device.unknownChecks += "$CARRIER_B@1"
        action.observe(target)
        assertThat(action.inventory.value!!.complete).isFalse()

        // The answer is there now, but a reconcile pass cannot change an answer that failed.
        device.unknownChecks.clear()
        action.observe(target)
        assertThat(action.inventory.value!!.complete).isFalse()

        // An event that can change the answer runs the inventory again, with no time gate.
        action.refreshInventory()

        assertThat(action.inventory.value!!.complete).isTrue()
    }

    @Test
    fun `the user disables one app and the read-back shows it`() = runTest {
        val actual = action.observe(target)
        val outcome = action.plan(DesiredState(target, value(CARRIER_A), "user"), actual)
        val change = (outcome as PlanOutcome.Change).plan

        assertThat(action.preflight(change)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(value(CARRIER_A)))
        assertThat(action.verify(change)).isInstanceOf(VerifyResult.Verified::class.java)
        assertThat(device.changes).containsExactly("disable:$CARRIER_A")
    }

    @Test
    fun `a memory that cannot be read counts as empty and the disable applies`() = runTest {
        store.state = null

        assertThat(action.preflight(plan(CarrierApps.NONE, value(CARRIER_A)))).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan(CarrierApps.NONE, value(CARRIER_A)), TxnId(1))).isEqualTo(ApplyResult.Applied(value(CARRIER_A)))
        assertThat(device.states[CARRIER_A]).isEqualTo(AppState.DISABLED)
    }

    @Test
    fun `a memory that cannot be written still disables and says the old value was not saved`() = runTest {
        store.writable = false

        val result = action.apply(plan(CarrierApps.NONE, value(CARRIER_A)), TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(value(CARRIER_A), oldValueNotSaved = true))
        assertThat(device.states[CARRIER_A]).isEqualTo(AppState.DISABLED)
    }

    @Test
    fun `an old value that cannot be read still disables and says the old value was not saved`() = runTest {
        // NightJar disabled the first app earlier; the read of its state fails once.
        store.state = CarrierAppMemory(disabled = listOf(CARRIER_A))
        device.states[CARRIER_A] = AppState.DISABLED
        device.failStateReads = 1
        val unknown = Plan(
            target,
            previousValue = null,
            previousAbsent = false,
            newValue = value(CARRIER_A, IMS),
            mechanism = CarrierAppInventoryAction.MECHANISM,
            previousUnknown = true,
        )

        assertThat(action.preflight(unknown)).isEqualTo(PreflightResult.Ready)
        val result = action.apply(unknown, TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(value(CARRIER_A, IMS), oldValueNotSaved = true))
        assertThat(device.states[IMS]).isEqualTo(AppState.DISABLED)
    }

    @Test
    fun `app states that cannot be read now still change from the planned old value`() = runTest {
        store.state = CarrierAppMemory(disabled = listOf(CARRIER_A))
        device.states[CARRIER_A] = AppState.DISABLED
        device.failStateReads = 1

        val result = action.apply(plan(value(CARRIER_A), CarrierApps.NONE), TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(CarrierApps.NONE, oldValueNotSaved = true))
        assertThat(device.states[CARRIER_A]).isEqualTo(AppState.ENABLED)
    }

    @Test
    fun `a revert goes on with a memory that cannot be read because the record names the app`() = runTest {
        action.apply(plan(CarrierApps.NONE, value(CARRIER_A)), TxnId(1))
        store.state = null

        assertThat(action.revert(record(prev = CarrierApps.NONE, new = value(CARRIER_A)))).isEqualTo(RevertResult.Reverted(CarrierApps.NONE))
        assertThat(device.states[CARRIER_A]).isEqualTo(AppState.ENABLED)
    }

    @Test
    fun `a second app is a separate change and its revert puts back only that app`() = runTest {
        action.observe(target)
        action.apply(plan(CarrierApps.NONE, value(CARRIER_A)), TxnId(1))
        val both = CarrierApps.valueOf(setOf(CARRIER_A, CARRIER_B))
        assertThat(action.apply(plan(value(CARRIER_A), both), TxnId(2))).isEqualTo(ApplyResult.Applied(both))

        val result = action.revert(record(prev = value(CARRIER_A), new = both))

        assertThat(result).isEqualTo(RevertResult.Reverted(value(CARRIER_A)))
        assertThat(device.states[CARRIER_B]).isEqualTo(AppState.ENABLED)
        assertThat(device.states[CARRIER_A]).isEqualTo(AppState.DISABLED)
    }

    @Test
    fun `revert and off enable the app again`() = runTest {
        action.observe(target)
        action.apply(plan(CarrierApps.NONE, value(CARRIER_A)), TxnId(1))

        assertThat(action.revert(record(prev = CarrierApps.NONE, new = value(CARRIER_A)))).isEqualTo(RevertResult.Reverted(CarrierApps.NONE))
        assertThat(device.states[CARRIER_A]).isEqualTo(AppState.ENABLED)

        action.apply(plan(CarrierApps.NONE, value(CARRIER_A)), TxnId(2))
        assertThat(action.apply(plan(value(CARRIER_A), CarrierApps.NONE), TxnId(3))).isEqualTo(ApplyResult.Applied(CarrierApps.NONE))
        assertThat(device.states[CARRIER_A]).isEqualTo(AppState.ENABLED)
    }

    @Test
    fun `a failed disable reads back the old value so the runtime reverts`() = runTest {
        device.failChange += CARRIER_A
        action.observe(target)
        val change = plan(CarrierApps.NONE, value(CARRIER_A))

        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(CarrierApps.NONE))
        assertThat(action.verify(change)).isNotInstanceOf(VerifyResult.Verified::class.java)
    }

    @Test
    fun `an app without carrier privileges is never disabled`() = runTest {
        action.observe(target)

        val plain = action.preflight(plan(CarrierApps.NONE, value(PLAIN))) as PreflightResult.Refused
        assertThat(plain.reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(action.apply(plan(CarrierApps.NONE, value(PLAIN)), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(device.changes).isEmpty()
    }

    @Test
    fun `a NightJar app is never a candidate and is never disabled`() = runTest {
        val own = "dev.nightjar.postmark"
        device.apps += InstalledApp(own, listOf(CERT_A))
        device.privileged += "$own@0"

        assertThat(action.observe(target).value).isEqualTo(CarrierApps.NONE)
        assertThat(CarrierApps.isPackage(own)).isFalse()
        assertThat(CarrierApps.encode("disable:$own")).isNull()
        assertThat(action.preflight(plan(CarrierApps.NONE, value(own)))).isInstanceOf(PreflightResult.Refused::class.java)
        assertThat(action.apply(plan(CarrierApps.NONE, value(own)), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(device.changes).isEmpty()
    }

    @Test
    fun `an app the user enabled again outside NightJar drops out of the value`() = runTest {
        action.observe(target)
        action.apply(plan(CarrierApps.NONE, value(CARRIER_A)), TxnId(1))
        device.states[CARRIER_A] = AppState.ENABLED

        assertThat(action.observe(target).value).isEqualTo(CarrierApps.NONE)
    }

    @Test
    fun `a stale previous value is refused`() = runTest {
        action.observe(target)
        val result = action.apply(plan(value(CARRIER_B), CarrierApps.valueOf(setOf(CARRIER_A, CARRIER_B))), TxnId(1))

        assertThat((result as ApplyResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
    }

    @Test
    fun `without a device binding nothing is supported`() = runTest {
        val bare = CarrierAppInventoryAction(null, store)

        assertThat(bare.observe(target).known).isFalse()
        assertThat(bare.preflight(plan(CarrierApps.NONE, value(CARRIER_A)))).isEqualTo(PreflightResult.Unsupported)
        assertThat(bare.apply(plan(CarrierApps.NONE, value(CARRIER_A)), TxnId(1))).isEqualTo(ApplyResult.Unsupported)
        assertThat(bare.revert(record(CarrierApps.NONE, value(CARRIER_A)))).isEqualTo(RevertResult.Unsupported)
    }

    @Test
    fun `the action is emergency sensitive so the runtime refuses a disable outside the normal state`() {
        assertThat(action.signallingCost).isFalse()
        assertThat(action.meta.requires).containsExactly(CarrierAppInventoryAction.PRIVILEGES)
    }

    @Test
    fun `the codec keeps one sorted value and encodes only off and a user choice`() {
        assertThat(CarrierApps.encode("detect")).isNull()
        assertThat(CarrierApps.encode("off")).isEqualTo(CarrierApps.NONE)
        assertThat(CarrierApps.encode("disable:$CARRIER_B,$CARRIER_A")).isEqualTo(value(CARRIER_A, CARRIER_B))
        assertThat(CarrierApps.encode("disable:bad name")).isNull()
        assertThat(CarrierApps.packagesOf(hex("$CARRIER_B,$CARRIER_A"))).isNull()
        assertThat(CarrierApps.packagesOf(hex("$CARRIER_A,$CARRIER_A"))).isNull()
        assertThat(CarrierApps.packagesOf(CarrierApps.NONE)).isEmpty()
        assertThat(Target(CarrierAppInventoryAction.FEATURE_ID, SimSlot.DEVICE)).isEqualTo(target)
    }

    private companion object {
        const val CARRIER_A = "com.example.carrier"
        const val CARRIER_B = "com.example.operator"
        const val IMS = "com.example.ims"
        const val PLAIN = "com.example.plain"
        const val CERT_A = "AA"
        const val CERT_B = "BB"
    }
}
