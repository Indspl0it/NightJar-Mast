package dev.nightjar.mast.dal.api.fakes.extra

import dev.nightjar.mast.dal.api.fakes.DEFAULT_TXN_CHECK
import dev.nightjar.mast.dal.api.fakes.FakeCallLog
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.fakes.FakeFaults
import dev.nightjar.mast.dal.api.fakes.READ_BACK_MISMATCH_TEXT
import dev.nightjar.mast.dal.api.fakes.describe
import dev.nightjar.mast.dal.api.fakes.fakeMeta
import dev.nightjar.mast.dal.api.fakes.guardChange
import dev.nightjar.mast.dal.api.fakes.toControlResult
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.DeviceControlProvider
import dev.nightjar.mast.dal.api.provider.extra.DeviceReadResult
import dev.nightjar.mast.dal.api.provider.extra.EgressRule
import kotlinx.coroutines.awaitCancellation

/**
 * The device settings of [FakeDeviceControlProvider].
 *
 * @property packages The app packages that the fake knows, with their enabled state.
 * @property bugReportUpload True when automatic bug report upload is on.
 * @property firewallRules The egress firewall rules.
 * @property gpsConfOverlay The GNSS configuration overlay values, by key.
 */
public data class FakeDeviceSettings(
    public val packages: Map<String, Boolean> = emptyMap(),
    public val bugReportUpload: Boolean = true,
    public val firewallRules: List<EgressRule> = emptyList(),
    public val gpsConfOverlay: Map<String, String> = emptyMap(),
)

/**
 * An in-memory [DeviceControlProvider].
 *
 * Reads: an injected fault gives [DeviceReadResult.Failed]; [FakeFault.Hang] suspends until the
 * caller cancels. Without the boot module ([bootModule] false) the firewall and GNSS overlay reads
 * give [DeviceReadResult.Unsupported].
 *
 * Every change runs these checks in order. A refused or failed change leaves the state unchanged.
 * 1. The firewall and GNSS overlay changes need the boot module, else [ControlResult.Unsupported].
 * 2. The journal transaction is valid ([txnCheck]), else [RefuseReason.NO_TXN].
 * 3. The emergency state is not checked.
 *    A restoring change, which sets the value back to its initial value, is allowed in every
 *    emergency state.
 * 4. An injected fault, if any, gives its result. [FakeFault.AppliedButReadBackDiffers] applies
 *    the change and returns [ControlResult.Failed] with [READ_BACK_MISMATCH_TEXT].
 * 5. The values are valid, else [RefuseReason.NOT_ALLOW_LISTED]: GNSS overlay keys are non-blank
 *    words of letters, digits, `_`, `.` and `-`; overlay values have no line break and no NUL; firewall rules have a non-blank package name and at most one rule per
 *    package and network. A package must be one that the fake knows, else
 *    [RefuseReason.NOT_AVAILABLE].
 *
 * A change has no read-back value.
 *
 * @param initial The initial settings.
 * @param bootModule True when the boot module is installed.
 */
public class FakeDeviceControlProvider(
    initial: FakeDeviceSettings = FakeDeviceSettings(),
    @Volatile public var bootModule: Boolean = true,
    override val meta: PluginMeta = fakeMeta("fake_device_control"),
) : DeviceControlProvider {
    private val lock = Any()
    private val original: FakeDeviceSettings = initial.copy(
        packages = initial.packages.toMap(),
        firewallRules = initial.firewallRules.toList(),
        gpsConfOverlay = initial.gpsConfOverlay.toMap(),
    )
    private var current: FakeDeviceSettings = original

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The journal check. A transaction that fails it is refused with [RefuseReason.NO_TXN]. */
    @Volatile public var txnCheck: (TxnId) -> Boolean = DEFAULT_TXN_CHECK

    /** The current settings, without a recorded call. */
    public val settings: FakeDeviceSettings
        get() = synchronized(lock) { current }

    override suspend fun setPackageEnabled(pkg: String, enabled: Boolean, txn: TxnId): ControlResult {
        callLog.record("setPackageEnabled", pkg, enabled, txn)
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take("setPackageEnabled")
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        return synchronized(lock) {
            if (pkg !in current.packages) {
                ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "the package is not installed")
            } else {
                current = current.copy(packages = current.packages + (pkg to enabled))
                done(fault)
            }
        }
    }

    override suspend fun setBugReportUpload(enabled: Boolean, txn: TxnId): ControlResult {
        callLog.record("setBugReportUpload", enabled, txn)
        return change("setBugReportUpload", txn) {
            it.copy(bugReportUpload = enabled)
        }
    }

    override suspend fun firewallRules(): DeviceReadResult<List<EgressRule>>? {
        callLog.record("firewallRules")
        if (!bootModule) return DeviceReadResult.Unsupported
        readFault("firewallRules")?.let { return it }
        return DeviceReadResult.Known(settings.firewallRules)
    }

    override suspend fun setFirewallRules(rules: List<EgressRule>, txn: TxnId): ControlResult {
        val copy = rules.toList()
        callLog.record("setFirewallRules", copy, txn)
        if (!bootModule) return ControlResult.Unsupported
        return change("setFirewallRules", txn, validate = {
            when {
                copy.any { it.packageName.isBlank() } -> "a firewall rule has no package name"

                copy.map { it.packageName to it.network }.toSet().size != copy.size ->
                    "two firewall rules name the same package and network"

                else -> null
            }
        }) { it.copy(firewallRules = copy) }
    }

    override suspend fun gpsConfOverlay(): DeviceReadResult<Map<String, String>>? {
        callLog.record("gpsConfOverlay")
        if (!bootModule) return DeviceReadResult.Unsupported
        readFault("gpsConfOverlay")?.let { return it }
        return DeviceReadResult.Known(settings.gpsConfOverlay)
    }

    override suspend fun setGpsConfOverlay(values: Map<String, String>, txn: TxnId): ControlResult {
        val copy = values.toMap()
        callLog.record("setGpsConfOverlay", copy, txn)
        if (!bootModule) return ControlResult.Unsupported
        return change("setGpsConfOverlay", txn, validate = {
            when {
                copy.keys.any { !isWord(it) } -> "a GNSS overlay key is not valid"

                copy.values.any { v -> v.any { it == '\n' || it == '\r' || it == '\u0000' } } ->
                    "a GNSS overlay value has a line break"

                else -> null
            }
        }) { it.copy(gpsConfOverlay = copy) }
    }

    private suspend fun change(
        method: String,
        txn: TxnId,
        validate: () -> String? = { null },
        update: (FakeDeviceSettings) -> FakeDeviceSettings,
    ): ControlResult {
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take(method)
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        validate()?.let { return ControlResult.Refused(RefuseReason.NOT_ALLOW_LISTED, it) }
        return synchronized(lock) {
            current = update(current)
            done(fault)
        }
    }

    private fun done(fault: FakeFault?): ControlResult =
        if (fault != null) ControlResult.Failed(READ_BACK_MISMATCH_TEXT) else ControlResult.Done(readBack = null)

    private suspend fun readFault(method: String): DeviceReadResult.Failed? {
        val fault = faults.take(method) ?: return null
        if (fault == FakeFault.Hang) awaitCancellation()
        return DeviceReadResult.Failed(fault.describe())
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf(
            "setPackageEnabled",
            "setBugReportUpload",
            "firewallRules",
            "setFirewallRules",
            "gpsConfOverlay",
            "setGpsConfOverlay",
        )

        private val WORD = Regex("[A-Za-z0-9_.-]{1,64}")

        private fun isWord(text: String): Boolean = WORD.matches(text)
    }
}
