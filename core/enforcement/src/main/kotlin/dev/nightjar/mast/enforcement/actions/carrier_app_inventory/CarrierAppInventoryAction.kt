package dev.nightjar.mast.enforcement.actions.carrier_app_inventory

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.NightJarPackages
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The carrier app inventory, with an optional disable of each app on the user's choice.
 *
 * Inventory: every installed package is checked for carrier privileges on each SIM through the
 * root helper. Each privileged app is listed with its SIM, certificate hash and source (the SIM
 * access rules, or the carrier configuration when its certificate list names the app's
 * certificate). The inventory runs again when the subscriptions, the build (an OTA) or the package
 * list change, and an app that was not privileged on that SIM before is flagged as new. The UI reads
 * [inventory]. Each run asks the phone service once for each package and SIM. A reconcile pass
 * never scans again for the same inputs: it cannot change an answer that failed. An incomplete run
 * (some answers missing) runs again only on an event that can change the answer: a package, SIM or
 * build change (the inputs change), or a carrier privilege event ([refreshInventory]). No timer
 * holds it back.
 *
 * Disable: each package is its own item of the action value. The value is the set of apps that
 * NightJar disabled, in the form `<package>,<package>` (sorted), or `none`. A user choice changes
 * one package at a time, so each transaction disables or enables one app, and its revert puts back
 * only that app. Only an app that has carrier privileges now can be disabled. An app that the user enabled again outside
 * NightJar drops out of the value.
 *
 * Every change runs at once. None waits for a call. A memory that cannot be read counts as empty.
 * A memory that cannot be written never stops a change: the change runs and the result says that
 * the old value was not saved.
 *
 * @param device The phone calls, or null when the app binds none: the action is then not supported.
 */
class CarrierAppInventoryAction(
    private val device: CarrierAppDevice?,
    private val memory: ActionMemoryStore<CarrierAppMemory>,
) : ActionPlugin {
    override val featureId: String = FEATURE_ID

    override val meta: PluginMeta = PluginMeta(
        id = FEATURE_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(PRIVILEGES),
        provides = emptySet(),
    )

    override val signallingCost: Boolean = false

    private val mutex = Mutex()
    private val inventoryFlow = MutableStateFlow<CarrierInventory?>(null)

    /** The last inventory, or null before the first one. */
    val inventory: StateFlow<CarrierInventory?> = inventoryFlow.asStateFlow()

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

    override suspend fun observe(target: Target): ActualState {
        val phone = device ?: return ActualState.unknown(target)
        if (!target.sim.isDevice) return ActualState.unknown(target)
        safe { refresh(phone, rescanIncomplete = false) }
        val disabled = safe { currentDisabled(phone) } ?: return ActualState.unknown(target)
        return ActualState(target, CarrierApps.valueOf(disabled), absent = false)
    }

    /**
     * Runs the inventory now when its inputs changed, or when the last one is incomplete, for a
     * reader outside the policy loop (the carrier privilege events: a package, SIM or carrier
     * configuration change, or the app coming to the foreground). Waits for a running apply or
     * revert. Null when the action has no phone binding or the inputs cannot be read; [inventory]
     * then keeps the last result.
     */
    suspend fun refreshInventory(): CarrierInventory? {
        val phone = device ?: return null
        return mutex.withLock { safe { refresh(phone, rescanIncomplete = true) } }
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != featureId || CarrierApps.packagesOf(desired.value) == null) return PlanOutcome.Unknown
        if (!actual.known || actual.absent || CarrierApps.packagesOf(actual.value) == null) return PlanOutcome.Unknown
        if (actual.value == desired.value) return PlanOutcome.NoChange
        return PlanOutcome.of(desired, actual, MECHANISM, risky = false)
    }

    @Suppress("ReturnCount")
    override suspend fun preflight(plan: Plan): PreflightResult {
        val phone = device ?: return PreflightResult.Unsupported
        if (!plan.target.sim.isDevice) return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the action is for the device")
        val next = CarrierApps.packagesOf(plan.newValue)
            ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        // An old value that could not be read does not stop the change. The apply checks the apps
        // that it really disables, from the states it reads then.
        if (plan.previousUnknown) return PreflightResult.Ready
        val previous = CarrierApps.packagesOf(plan.previousValue)
            ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.previousValue} is not known")
        return checkDisable(phone, next - previous) ?: PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val phone = device ?: return ApplyResult.Unsupported
        val next = CarrierApps.packagesOf(plan.newValue)
            ?: return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        val previous = if (plan.previousUnknown) {
            null
        } else {
            CarrierApps.packagesOf(plan.previousValue)
                ?: return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.previousValue} is not known")
        }
        return mutex.withLock { change(phone, plan, previous, next) }
    }

    /**
     * Changes the disabled apps to [next]. [previous] is the planned old value, or null when it
     * could not be read. App states that cannot be read now do not stop the change: it starts from
     * [previous] (or from no disabled app), and the result says that the old value was not saved.
     */
    @Suppress("ReturnCount")
    private suspend fun change(phone: CarrierAppDevice, plan: Plan, previous: Set<String>?, next: Set<String>): ApplyResult {
        val now = safe { currentDisabled(phone) }
        if (now != null && previous != null && now != previous) {
            return ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "expected ${plan.previousValue}, found ${CarrierApps.valueOf(now)}")
        }
        val oldUnknown = previous == null || now == null
        val base = previous ?: now ?: emptySet()
        val toDisable = next - base
        checkDisable(phone, toDisable)?.let { refused ->
            return ApplyResult.Refused((refused as PreflightResult.Refused).reason, refused.detail)
        }
        val result = setStates(phone, disable = toDisable, enable = base - next)
        // The memory may lack the new apps when it could not be written, so they are named here.
        val after = safe { currentDisabled(phone, toDisable) } ?: return ApplyResult.Uncertain("the app states cannot be read back")
        if (!result.ok) NjLog.w(TAG, "A package change of $FEATURE_ID failed; the read-back shows the state.")
        return ApplyResult.Applied(CarrierApps.valueOf(after), oldValueNotSaved = result.bridgeNotSaved || oldUnknown)
            .savedFlag(result.saved)
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    @Suppress("ReturnCount")
    override suspend fun revert(record: JournalRecord): RevertResult {
        val phone = device ?: return RevertResult.Unsupported
        if (record.state == JournalState.ABORTED) return RevertResult.NothingToRevert("The transaction changed nothing.")
        if (record.state == JournalState.REVERTED) return RevertResult.NothingToRevert("The transaction is already reverted.")
        val previous = record.prevValue?.let(CarrierApps::packagesOf)
            ?: return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "the previous value is not known")
        val changed = record.newValue?.let(CarrierApps::packagesOf)
            ?: return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "the new value is not known")
        // Only the apps of this transaction go back. A revert never waits. The record names the
        // apps, so a memory that cannot be read or written does not stop it.
        return mutex.withLock {
            val disable = previous - changed
            val ok = setStates(phone, disable = disable, enable = changed - previous).ok
            val after = safe { currentDisabled(phone, disable) }
                ?: return@withLock RevertResult.Uncertain("the app states cannot be read back")
            if (!ok) return@withLock RevertResult.Uncertain("a package did not change back")
            RevertResult.Reverted(CarrierApps.valueOf(after))
        }
    }

    /** A refusal when one of [packages] may not be disabled now, else null. */
    private suspend fun checkDisable(phone: CarrierAppDevice, packages: Set<String>): PreflightResult? {
        if (packages.isEmpty()) return null
        packages.firstOrNull { NightJarPackages.isNightJar(it) }?.let {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "$it is a NightJar app")
        }
        val privileged = safe { refresh(phone, rescanIncomplete = false) }?.packages
            ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the inventory cannot be read")
        packages.firstOrNull { it !in privileged }?.let {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "$it has no carrier privileges")
        }
        return null
    }

    /** The outcome of [setStates]: [ok] is false when a package call failed, [saved] is false when a memory write failed. */
    private class StateChange(val ok: Boolean, val saved: Boolean, val bridgeNotSaved: Boolean = false)

    /**
     * Disables [disable] and enables [enable]. The memory is written first for a disable, so a
     * crash leaves the app in the value and a revert or "off" can enable it, and after an enable.
     * A memory that cannot be read counts as empty. A memory that cannot be written does not stop
     * the change: [StateChange.saved] is then false.
     */
    private suspend fun setStates(phone: CarrierAppDevice, disable: Set<String>, enable: Set<String>): StateChange {
        var saved = true
        val start = memory.load() ?: CarrierAppMemory()
        if (disable.isNotEmpty() && !memory.save(start.copy(disabled = (start.disabled + disable).distinct().sorted()))) {
            saved = false
        }
        var ok = true
        var bridgeNotSaved = false
        for (pkg in disable) {
            val change = safe { phone.setAppEnabled(pkg, false) }
            if (change?.oldValueNotSaved == true) bridgeNotSaved = true
            ok = (change?.done == true) && ok
        }
        val enabled = enable.filter { pkg ->
            val change = safe { phone.setAppEnabled(pkg, true) }
            if (change?.oldValueNotSaved == true) bridgeNotSaved = true
            change?.done == true
        }
        if (enabled.size != enable.size) ok = false
        if (enabled.isNotEmpty()) {
            val now = memory.load() ?: CarrierAppMemory()
            // An enable that cannot be written down is no error: the app drops out at the next read.
            memory.save(now.copy(disabled = now.disabled - enabled.toSet()))
        }
        return StateChange(ok, saved, bridgeNotSaved)
    }

    /**
     * The apps that NightJar disabled and that are disabled now. An app that is enabled again or
     * removed drops out of the memory. Null when a state cannot be read. A memory that cannot be
     * read counts as empty. [extra] names apps that NightJar just disabled and that the memory
     * may not hold when it could not be written.
     */
    private suspend fun currentDisabled(phone: CarrierAppDevice, extra: Set<String> = emptySet()): Set<String>? {
        val state = memory.load() ?: CarrierAppMemory()
        val still = LinkedHashSet<String>()
        for (pkg in (state.disabled + extra).distinct()) {
            when (phone.appState(pkg) ?: return null) {
                AppState.DISABLED -> still += pkg
                AppState.ENABLED, AppState.NOT_INSTALLED -> Unit
            }
        }
        if (still.size != state.disabled.size && state.disabled.isNotEmpty()) memory.save(state.copy(disabled = still.sorted()))
        return still
    }

    /**
     * Runs the inventory when the subscriptions, the build or the package list changed since the
     * last one, else gives the last one. An incomplete last one runs again only when
     * [rescanIncomplete] is true (an event that can change the answer). Null when the inputs cannot
     * be read.
     */
    @Suppress("ReturnCount")
    private suspend fun refresh(phone: CarrierAppDevice, rescanIncomplete: Boolean): CarrierInventory? {
        val subscriptions = phone.subscriptions() ?: return null
        val apps = phone.installedApps() ?: return null
        val fingerprint = phone.buildFingerprint().orEmpty()
        val key = buildString {
            append(subscriptions.toSortedMap().entries.joinToString(",") { "${it.key}:${it.value}" })
            append('|').append(fingerprint)
            append('|').append(apps.map { it.packageName }.sorted().hashCode())
        }
        val state = memory.load() ?: CarrierAppMemory()
        inventoryFlow.value?.let { last ->
            // The same inputs give the same answers: the last one is kept. An incomplete one is
            // asked again only on an event that can change an answer, never by a reconcile pass.
            if (state.inventoryKey == key && (last.complete || !rescanIncomplete)) return last
        }
        val known = state.known.toSet()
        val found = ArrayList<CarrierApp>()
        var complete = true
        for (slot in subscriptions.keys.sorted()) {
            val configCerts = phone.carrierConfigCertificates(slot)
            for (app in apps.sortedBy { it.packageName }) {
                if (!CarrierApps.isPackage(app.packageName)) continue
                when (phone.hasCarrierPrivileges(slot, app.packageName)) {
                    true -> found += CarrierApp(
                        packageName = app.packageName,
                        slot = slot,
                        certSha256 = app.certSha256.firstOrNull(),
                        source = sourceOf(app, configCerts),
                        newlyPrivileged = state.inventoryKey != null && CarrierApps.keyOf(app.packageName, slot) !in known,
                    )
                    false -> Unit
                    null -> complete = false
                }
            }
        }
        val inventory = CarrierInventory(found, complete)
        inventoryFlow.value = inventory
        val keys = found.map { CarrierApps.keyOf(it.packageName, it.slot) }
        // An incomplete inventory keeps the known list, so a missed answer does not flag an app twice.
        val nextKnown = if (complete) keys else (state.known + keys).distinct()
        memory.save(state.copy(known = nextKnown.sorted(), inventoryKey = key))
        for (app in found.filter { it.newlyPrivileged }) {
            NjLog.i(TAG, "New carrier privileged app on SIM ${app.slot}: ${app.packageName}.")
        }
        return inventory
    }

    private fun sourceOf(app: InstalledApp, configCerts: Set<String>?): PrivilegeSource = when {
        configCerts == null -> PrivilegeSource.UNKNOWN
        app.certSha256.any { it.uppercase() in configCerts } -> PrivilegeSource.CARRIER_CONFIG
        else -> PrivilegeSource.SIM_RULES
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> safe(block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "A call of $FEATURE_ID failed (${e::class.java.simpleName}).")
        null
    }

    companion object {

        /** The feature and action ID. */
        const val FEATURE_ID: String = "carrier_app_inventory"

        /** The mechanism name in the journal: a package state change through `pm`. */
        const val MECHANISM: String = "package_state"

        /** The capability: the carrier privilege check through the root helper. */
        val PRIVILEGES: CapabilityId = CapabilityId("obs.carrier.privileges")

        private const val TAG = "NjCarrierApps"

        /** The device target of the action. */
        fun target(): Target = Target(FEATURE_ID, SimSlot.DEVICE)
    }
}
