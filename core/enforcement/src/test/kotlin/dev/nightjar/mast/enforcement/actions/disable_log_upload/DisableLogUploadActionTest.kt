package dev.nightjar.mast.enforcement.actions.disable_log_upload

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.disable_log_upload.DisableLogUploadAction.Companion.OFF
import dev.nightjar.mast.enforcement.actions.disable_log_upload.DisableLogUploadAction.Companion.ON
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DisableLogUploadActionTest {
    private val stats = "com.oplus.statistics.rom"
    private val feedback = "com.google.android.feedback"
    private val target = Target(DisableLogUploadAction.ID, SimSlot(0))

    /** An in-memory phone: package states and settings. */
    private class FakeDevice : LogUploadDevice {
        val packages = linkedMapOf(
            "com.oplus.statistics.rom" to PackageState.ENABLED,
            "com.google.android.feedback" to PackageState.ENABLED,
            "com.oplus.nhs" to PackageState.ENABLED,
        )
        val settings = linkedMapOf<String, String?>(
            "system/oplus_customize_cta_user_experience" to "1",
            "global/bug_report" to null,
        )
        val calls = mutableListOf<String>()

        /** Package writes that report success but change nothing. */
        val ignored = mutableSetOf<String>()
        var onWrite: () -> Unit = {}

        /** The bridge answer of each package change carries the old-value-not-saved flag. */
        var bridgeNotSaved = false

        /** Package writes that the phone refuses. */
        val refused = mutableSetOf<String>()

        /** The number of next package state reads that get no answer. */
        var failNextPackageReads = 0

        override suspend fun packageState(pkg: String): PackageState? {
            if (failNextPackageReads > 0) {
                failNextPackageReads -= 1
                return null
            }
            return packages[pkg] ?: PackageState.NOT_INSTALLED
        }

        override suspend fun setPackageEnabled(pkg: String, enabled: Boolean): PackageChange {
            calls += "$pkg=$enabled"
            onWrite()
            if (pkg in refused) return PackageChange(done = false, oldValueNotSaved = false)
            if (pkg !in ignored) packages[pkg] = if (enabled) PackageState.ENABLED else PackageState.DISABLED
            return PackageChange(done = true, oldValueNotSaved = bridgeNotSaved)
        }

        /** Every setting read gives no answer. */
        var settingsUnreadable = false

        override suspend fun readSetting(namespace: SettingNamespace, key: String): SettingRead =
            if (settingsUnreadable) SettingRead.Unknown else SettingRead.Value(settings["${namespace.key}/$key"])

        override suspend fun writeSetting(namespace: SettingNamespace, key: String, value: String?): Boolean {
            calls += "${namespace.key}/$key=$value"
            onWrite()
            settings["${namespace.key}/$key"] = value
            return true
        }
    }

    private class MemoryStore(var state: LogUploadMemoryState? = LogUploadMemoryState()) : LogUploadMemoryStore {
        var failSave = false

        override suspend fun load(): LogUploadMemoryState? = state

        override suspend fun save(state: LogUploadMemoryState): Boolean {
            if (failSave) return false
            this.state = state
            return true
        }
    }

    private fun action(
        device: LogUploadDevice? = FakeDevice(),
        memory: LogUploadMemoryStore = MemoryStore(),
        inventory: LogUploadInventory = ReferencePhoneInventory.INVENTORY,
    ) = DisableLogUploadAction(device, memory, inventory)

    private fun request(action: DisableLogUploadAction, value: String) =
        EnforcementRequest(action, DesiredState(target, value, "test"), "policy")

    @Test
    fun `turning it on disables each listed package and sets each setting, each read back`() = runTest {
        val device = FakeDevice()
        val action = action(device)
        val rig = Rig()

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)
        assertThat(device.packages[feedback]).isEqualTo(PackageState.DISABLED)
        assertThat(device.settings["system/oplus_customize_cta_user_experience"]).isEqualTo("0")
        assertThat(device.settings["global/bug_report"]).isEqualTo("0")
        assertThat(rig.only().readback).isEqualTo(ON)
        assertThat(action.observe(target).value).isEqualTo(ON)
        // A package that is not in the list is never touched.
        assertThat(device.packages["com.oplus.nhs"]).isEqualTo(PackageState.ENABLED)
    }

    @Test
    fun `a bridge answer that did not save the old package state reaches the apply result`() = runTest {
        val device = FakeDevice().apply { bridgeNotSaved = true }
        val action = action(device)
        val plan = Plan(target, OFF, false, ON, DisableLogUploadAction.MECHANISM)

        val result = action.apply(plan, TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(ON, oldValueNotSaved = true))
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)
    }

    @Test
    fun `a package that is missing or already disabled counts as done and is not written`() = runTest {
        val device = FakeDevice()
        device.packages.remove(feedback)
        device.packages[stats] = PackageState.DISABLED
        val action = action(device)

        val outcome = Rig().runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(device.calls.filter { it.startsWith("com.") }).isEmpty()
    }

    @Test
    fun `a read-back mismatch fails the record with the read-back and writes nothing back`() = runTest {
        val device = FakeDevice()
        device.ignored += feedback
        val action = action(device)
        val rig = Rig()

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        assertThat((outcome as TransactionOutcome.Failed).reason).startsWith("readback_mismatch")
        assertThat(outcome.reason).contains("actual=$OFF")
        assertThat(rig.only().state).isEqualTo(JournalState.FAILED)
        // The items that did change stay changed: no second write puts them back.
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)
        assertThat(device.settings["system/oplus_customize_cta_user_experience"]).isEqualTo("0")
        assertThat(device.calls).doesNotContain("$stats=true")
        assertThat(device.calls.count { it.startsWith("system/oplus_customize_cta_user_experience=") }).isEqualTo(1)
    }

    @Test
    fun `a refused write is reported with the state read back and no item is written twice`() = runTest {
        val device = FakeDevice()
        device.refused += feedback
        val memory = MemoryStore()
        val action = action(device, memory)
        val plan = Plan(target, OFF, false, ON, DisableLogUploadAction.MECHANISM)

        val result = action.apply(plan, TxnId(1))

        // The read-back value goes to the runtime, which ends the record failed with it.
        assertThat(result).isEqualTo(ApplyResult.Applied(OFF))
        assertThat(device.calls).containsNoDuplicates()
        assertThat(device.calls).doesNotContain("$stats=true")
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)
        // The changed items stay held, so switch-off and Restore everything put them back.
        assertThat(memory.state?.held?.keys).contains(DisableLogUploadAction.packageItem(stats))
    }

    @Test
    fun `one failed old-value read still applies and says the old value was not saved`() = runTest {
        val device = FakeDevice()
        val action = action(device)
        val rig = Rig()
        // The runtime's first read fails, so the plan has no old value.
        device.failNextPackageReads = 1

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat((outcome as TransactionOutcome.Committed).oldValueNotSaved).isTrue()
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)
    }

    @Test
    fun `an item that cannot be read gets its target value with no old value kept`() = runTest {
        val device = FakeDevice()
        val memory = MemoryStore()
        val action = action(device, memory)
        val plan = Plan(target, OFF, false, ON, DisableLogUploadAction.MECHANISM)
        // The first package read of the apply fails.
        device.failNextPackageReads = 1

        val result = action.apply(plan, TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(ON, oldValueNotSaved = true))
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)
        assertThat(memory.state?.held?.keys).doesNotContain(DisableLogUploadAction.packageItem(stats))
        assertThat(memory.state?.held?.keys).contains(DisableLogUploadAction.packageItem(feedback))
    }

    @Test
    fun `revert enables the packages and restores the settings`() = runTest {
        val device = FakeDevice()
        val action = action(device)
        val rig = Rig()
        rig.runtime.execute(request(action, ON))

        val result = action.revert(rig.only())

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(device.packages[stats]).isEqualTo(PackageState.ENABLED)
        assertThat(device.packages[feedback]).isEqualTo(PackageState.ENABLED)
        assertThat(device.settings["system/oplus_customize_cta_user_experience"]).isEqualTo("1")
        assertThat(device.settings["global/bug_report"]).isNull()
        assertThat(action.observe(target).value).isEqualTo(OFF)
    }

    @Test
    fun `turning it off puts back only what NightJar changed`() = runTest {
        val device = FakeDevice()
        device.packages[feedback] = PackageState.DISABLED
        val action = action(device)
        val rig = Rig()
        rig.runtime.execute(request(action, ON))

        val outcome = rig.runtime.execute(request(action, OFF))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(device.packages[stats]).isEqualTo(PackageState.ENABLED)
        // The user disabled it before NightJar: it stays disabled.
        assertThat(device.packages[feedback]).isEqualTo(PackageState.DISABLED)
    }

    @Test
    fun `off when NightJar changed nothing plans no change`() = runTest {
        val device = FakeDevice()
        device.packages.keys.forEach { device.packages[it] = PackageState.DISABLED }
        device.settings.keys.forEach { device.settings[it] = "0" }
        val action = action(device)

        val plan = action.plan(DesiredState(target, OFF, "test"), action.observe(target))

        assertThat(plan).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `an update that enables a package again reads as off and the action applies again`() = runTest {
        val device = FakeDevice()
        val action = action(device)
        val rig = Rig()
        rig.runtime.execute(request(action, ON))

        device.packages[stats] = PackageState.ENABLED
        assertThat(action.observe(target).value).isEqualTo(OFF)

        val outcome = rig.runtime.execute(request(action, ON))
        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)

        // The first value before NightJar is kept, so turning it off restores the original state.
        rig.runtime.execute(request(action, OFF))
        assertThat(device.packages[stats]).isEqualTo(PackageState.ENABLED)
        assertThat(device.settings["global/bug_report"]).isNull()
    }

    @Test
    fun `without the device binding the action is not supported and values are unknown`() = runTest {
        val action = action(device = null)

        assertThat(action.observe(target).known).isFalse()
        val plan = Plan(target, OFF, false, ON, DisableLogUploadAction.MECHANISM)
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Unsupported)
    }

    @Test
    fun `a memory that cannot be saved still changes and says the old values were not saved`() = runTest {
        val device = FakeDevice()
        val memory = MemoryStore().apply { failSave = true }
        val action = action(device, memory)
        val plan = Plan(target, OFF, false, ON, DisableLogUploadAction.MECHANISM)

        val result = action.apply(plan, TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(ON, oldValueNotSaved = true))
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)
    }

    @Test
    fun `a memory that cannot be read counts as empty and the change applies`() = runTest {
        val device = FakeDevice()
        val action = action(device, MemoryStore(state = null))
        val plan = Plan(target, OFF, false, ON, DisableLogUploadAction.MECHANISM)

        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan, TxnId(1))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(device.packages[stats]).isEqualTo(PackageState.DISABLED)
    }

    @Test
    fun `a revert with a memory that cannot be read has nothing to revert`() = runTest {
        val device = FakeDevice()
        val memory = MemoryStore()
        val action = action(device, memory)
        val rig = Rig()
        rig.runtime.execute(request(action, ON))
        memory.state = null

        assertThat(action.revert(rig.only())).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun `a revert with no stored values for its transaction has nothing to revert and writes nothing`() = runTest {
        val device = FakeDevice()
        val memory = MemoryStore()
        val action = action(device, memory)
        val rig = Rig()
        rig.runtime.execute(request(action, ON))
        memory.state = LogUploadMemoryState()
        device.calls.clear()

        assertThat(action.revert(rig.only())).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(device.calls).isEmpty()
    }

    @Test
    fun `a revert with a current state that cannot be read writes every stored value back`() = runTest {
        val device = FakeDevice()
        val action = action(device)
        val rig = Rig()
        rig.runtime.execute(request(action, ON))
        val record = rig.only()
        device.settingsUnreadable = true
        device.calls.clear()

        val result = action.revert(record)

        assertThat(device.calls).contains("$stats=true")
        assertThat(device.packages[stats]).isEqualTo(PackageState.ENABLED)
        assertThat(result).isNotInstanceOf(RevertResult.Refused::class.java)
    }

    @Test
    fun `only on and off are encoded`() {
        assertThat(DisableLogUploadAction.encode("on")).isEqualTo(ON)
        assertThat(DisableLogUploadAction.encode("off")).isEqualTo(OFF)
        assertThat(DisableLogUploadAction.encode("suggest")).isNull()
        assertThat(DisableLogUploadAction.encode("suspended:emergency")).isNull()
    }

    @Test
    fun `a phone without an inventory is not supported and nothing is read`() = runTest {
        val device = FakeDevice()
        val none = DisableLogUploadAction(device, MemoryStore(), LogUploadInventorySource { null })
        val empty = DisableLogUploadAction(device, MemoryStore(), LogUploadInventorySource { LogUploadInventory.EMPTY })
        val broken = DisableLogUploadAction(device, MemoryStore(), LogUploadInventorySource { error("bad profile") })

        for (action in listOf(none, empty, broken)) {
            assertThat(action.observe(target).known).isFalse()
        }
        val plan = Plan(target, OFF, false, ON, DisableLogUploadAction.MECHANISM, risky = false)
        assertThat(none.preflight(plan)).isEqualTo(PreflightResult.Unsupported)
    }
}
