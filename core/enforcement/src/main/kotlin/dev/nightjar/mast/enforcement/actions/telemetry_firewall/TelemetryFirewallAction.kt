package dev.nightjar.mast.enforcement.actions.telemetry_firewall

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
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The telemetry firewall: while it is on, the bridge blocks all network traffic of the telemetry
 * packages that the device profile lists, with one reject rule per app uid in the NightJar
 * telemetry chain. The bridge uses the chain of the boot module, or makes it without the module.
 *
 * Values, in the canonical form of this action (hexadecimal bytes):
 * - [ON] (`01`): the rules in force are exactly the uids of the listed packages that are installed.
 * - [OFF] (`00`): no rule is in force.
 * - [DRIFT] (`02`): some rules are in force, but not exactly those uids. This happens after an
 *   app update or install changed the uids. The reconciler then applies the rules again.
 *
 * Rules live in the kernel only. After a reboot no rule is in force, so the value is [OFF] and the
 * reconciler applies the rules again.
 *
 * - When the bridge cannot make the telemetry chain, the state is unknown and nothing is planned.
 * - Without a [TelemetryFirewallPort] binding the action is not supported.
 * - Turning it on needs at least one listed package installed; else it is refused.
 * - Turning it on, turning it off and every revert run at once. None waits for a call.
 * - The core system users (uid 0 to 9999) never get a rule: the bridge refuses them, and the boot
 *   module sends their traffic past the telemetry chain. Phone, IMS and emergency traffic run as
 *   those users.
 *
 * The rules cause no signalling.
 */
@Singleton
class TelemetryFirewallAction internal constructor(
    private val port: TelemetryFirewallPort?,
    private val targets: TelemetryTargets?,
) : ActionPlugin {
    @Inject
    constructor(
        port: Optional<TelemetryFirewallPort>,
        targets: Optional<TelemetryTargets>,
    ) : this(port.orElse(null), targets.orElse(null))

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    override val featureId: String = ID
    override val signallingCost: Boolean = false

    private val mutex = Mutex()

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

    override suspend fun observe(target: Target): ActualState {
        val firewall = port ?: return ActualState.unknown(target)
        val value = currentValue(firewall) ?: return ActualState.unknown(target)
        return ActualState(target, value, absent = false)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.value != ON && desired.value != OFF) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        if (desired.value == actual.value) return PlanOutcome.NoChange
        return PlanOutcome.Change(
            Plan(
                target = desired.target,
                previousValue = actual.value,
                previousAbsent = false,
                newValue = desired.value,
                mechanism = MECHANISM,
                risky = false,
            ),
        )
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (port == null) return PreflightResult.Unsupported
        if (plan.newValue != ON && plan.newValue != OFF) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        if (plan.newValue == ON) {
            val uids = targetUids()
                ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the telemetry packages cannot be read")
            if (uids.isEmpty()) return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, NO_TARGETS)
        }
        return PreflightResult.Ready
    }

    @Suppress("ReturnCount")
    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val firewall = port ?: return ApplyResult.Unsupported
        val on = when (plan.newValue) {
            ON -> true
            OFF -> false
            else -> return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "unknown value")
        }
        return mutex.withLock {
            // Rules that cannot be read do not stop the change: it applies and the old rules are not saved.
            val current = currentValue(firewall)
            if (current != null && !plan.previousUnknown && current != plan.previousValue) {
                return@withLock ApplyResult.Refused(
                    RefuseReason.PREV_MISMATCH,
                    "expected ${plan.previousValue}, found $current",
                )
            }
            val answer = if (on) {
                val uids = targetUids()
                    ?: return@withLock ApplyResult.Failed("the telemetry packages cannot be read")
                if (uids.isEmpty()) return@withLock ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, NO_TARGETS)
                call("replace") { firewall.replace(uids, txn) }
            } else {
                call("clear") { firewall.clear(txn) }
            }
            when (val change = answer ?: FirewallChange.Failed("the bridge call failed")) {
                is FirewallChange.Done -> currentValue(firewall)
                    ?.let { ApplyResult.Applied(it, oldValueNotSaved = current == null || plan.previousUnknown) }
                    ?: ApplyResult.Uncertain("the telemetry rules cannot be read back")
                is FirewallChange.Refused -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, change.reason)
                FirewallChange.NeedsModule -> ApplyResult.Unsupported
                is FirewallChange.Failed -> ApplyResult.Uncertain(change.reason)
            }
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    @Suppress("ReturnCount")
    override suspend fun revert(record: JournalRecord): RevertResult {
        val firewall = port ?: return RevertResult.Unsupported
        val toOn = when (record.prevValue) {
            ON -> true
            // The exact earlier rules of a drifted state are not kept. A revert to it removes every
            // NightJar rule, which is the stock firewall.
            OFF, DRIFT -> false
            else -> return RevertResult.NothingToRevert("The earlier rules were not saved, so there are none to put back.")
        }
        return mutex.withLock {
            val value = currentValue(firewall)
            val current = ActualState(Target(ID, record.sim ?: SimSlot.DEVICE), value, absent = false)
            if (value == null && !toOn) {
                // The rules cannot be read, but a clear is always safe: it only removes NightJar rules.
                return@withLock revertResult(call("clear") { firewall.clear(record.txnId) }, firewall)
            }
            // Rules that cannot be read do not stop the revert.
            revertPrecheck(record, current)?.let { return@withLock it }
            val change = if (toOn) {
                val uids = targetUids()
                    ?: return@withLock RevertResult.Failed("the telemetry packages cannot be read")
                if (uids.isEmpty()) return@withLock RevertResult.Refused(RefuseReason.NOT_AVAILABLE, NO_TARGETS)
                call("replace") { firewall.replace(uids, record.txnId) }
            } else {
                call("clear") { firewall.clear(record.txnId) }
            }
            revertResult(change, firewall)
        }
    }

    private suspend fun revertResult(change: FirewallChange?, firewall: TelemetryFirewallPort): RevertResult =
        when (change ?: FirewallChange.Failed("the bridge call failed")) {
            is FirewallChange.Done -> currentValue(firewall)?.let { RevertResult.Reverted(it) }
                ?: RevertResult.Uncertain("the telemetry rules cannot be read back")
            is FirewallChange.Refused -> RevertResult.Failed("the bridge refused the revert")
            FirewallChange.NeedsModule -> RevertResult.NothingToRevert("The telemetry chain is not there.")
            is FirewallChange.Failed -> RevertResult.Uncertain("the revert did not answer")
        }

    /** The value of the rules in force, or null when it cannot be worked out. */
    private suspend fun currentValue(firewall: TelemetryFirewallPort): String? {
        val read = call("list") { firewall.list() } ?: return null
        val rules = when (read) {
            is FirewallRead.Rules -> read.uids
            FirewallRead.NeedsModule, is FirewallRead.Failed -> return null
        }
        if (rules.isEmpty()) return OFF
        val wanted = targetUids() ?: return null
        return if (wanted.isNotEmpty() && rules == wanted) ON else DRIFT
    }

    /** The uids to block, without uids outside the app range. Null when they cannot be read. */
    private suspend fun targetUids(): Set<Int>? {
        val source = targets ?: return emptySet()
        val uids = call("targets") { source.uids() } ?: return null
        return uids.filterTo(LinkedHashSet()) { isAppUid(it) }
    }

    /** Runs a port call. A failure gives null, so the state counts as not known. */
    private suspend fun <T> call(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The telemetry firewall call '$what' failed (${e::class.java.simpleName}).")
        null
    }

    companion object {
        const val ID: String = "telemetry_firewall"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "egress_firewall"

        /** The rules in force are the telemetry uids. */
        const val ON: String = "01"

        /** No rule is in force. */
        const val OFF: String = "00"

        /** Some rules are in force, but not the telemetry uids. */
        const val DRIFT: String = "02"

        private const val NO_TARGETS = "the device profile lists no installed telemetry package"
        private const val TAG = "NjTelemetryFirewall"

        private const val PER_USER_RANGE = 100_000
        private const val FIRST_APP_ID = 10_000
        private const val LAST_APP_ID = 19_999

        /** True for an app uid of any user: app id 10000 to 19999. */
        fun isAppUid(uid: Int): Boolean = uid >= 0 && uid % PER_USER_RANGE in FIRST_APP_ID..LAST_APP_ID

        /**
         * The canonical value of a feature value: `on` is [ON], `off` is [OFF]. Any other value is
         * not encoded, and the caller must not plan it.
         */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> ON
            "off" -> OFF
            else -> null
        }
    }
}
