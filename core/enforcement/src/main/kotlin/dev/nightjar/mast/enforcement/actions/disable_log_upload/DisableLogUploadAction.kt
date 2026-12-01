package dev.nightjar.mast.enforcement.actions.disable_log_upload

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
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Disables automatic bug report and modem log upload: it disables the uploader packages of the
 * inventory for user 0 and sets the upload settings.
 *
 * Values, in the canonical form of this action (hexadecimal bytes):
 * - [ON] (`01`): every listed package that is on the phone is disabled and every listed setting has
 *   its target value.
 * - [OFF] (`00`): anything else.
 *
 * Turning it on remembers the value of each item before NightJar first changed it. Turning it off
 * puts back only those values, so a package that the user disabled stays disabled. A revert of one
 * transaction puts back the item values from right before that transaction. Both survive a restart
 * in [LogUploadMemoryStore], and the memory is written before the first change. A memory that
 * cannot be read counts as empty. A memory that cannot be written never stops the change: it runs,
 * and the result says that the old values were not saved.
 *
 * The action does not touch emergency service: it is not emergency sensitive and causes no
 * signalling. Without a [LogUploadDevice] binding, or without an inventory for this phone (the
 * device profile lists none), it is not supported and every value is unknown.
 */
@Singleton
class DisableLogUploadAction internal constructor(
    private val boundDevice: LogUploadDevice?,
    private val memory: LogUploadMemoryStore,
    private val inventorySource: LogUploadInventorySource,
) : ActionPlugin {
    internal constructor(device: LogUploadDevice?, memory: LogUploadMemoryStore, inventory: LogUploadInventory) :
        this(device, memory, LogUploadInventorySource { inventory })

    @Inject
    constructor(
        device: Optional<LogUploadDevice>,
        memory: LogUploadMemoryStore,
        inventory: Optional<LogUploadInventorySource>,
    ) : this(device.orElse(null), memory, inventory.orElse(LogUploadInventorySource { null }))

    /** The inventory of this phone, read once at the first use. Null when the phone has none. */
    private val loaded: LogUploadInventory? by lazy {
        try {
            inventorySource.inventory()?.takeIf { it.packages.isNotEmpty() || it.settings.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The log upload inventory cannot be read (${e::class.java.simpleName}).")
            null
        }
    }

    /** The inventory, or an empty one. The device is null whenever the inventory is missing. */
    private val inventory: LogUploadInventory get() = loaded ?: LogUploadInventory.EMPTY

    /** The bound device, only while the phone has an inventory. */
    private val device: LogUploadDevice? get() = boundDevice?.takeIf { loaded != null }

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
        val dev = device ?: return ActualState.unknown(target)
        val items = readItems(dev) ?: return ActualState.unknown(target)
        return ActualState(target, valueOf(items), absent = false)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.value != ON && desired.value != OFF) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        if (desired.value == actual.value) return PlanOutcome.NoChange
        if (desired.value == OFF) {
            // A memory that cannot be read counts as empty: NightJar knows of no change to put back.
            val state = memory.load() ?: LogUploadMemoryState()
            // NightJar changed nothing: the current state is the user's own.
            if (state.held.isEmpty()) return PlanOutcome.NoChange
        }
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
        if (device == null) return PreflightResult.Unsupported
        if (plan.newValue != ON && plan.newValue != OFF) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = mutex.withLock {
        val dev = device ?: return@withLock ApplyResult.Unsupported
        // Items that cannot be read do not stop the change: each gets its target value with no old
        // value saved, and the result says so.
        val (items, unreadable) = readKnownItems(dev)
        val oldUnknown = plan.previousUnknown || unreadable.isNotEmpty()
        if (!oldUnknown) {
            val current = valueOf(items)
            if (current != plan.previousValue) {
                return@withLock ApplyResult.Refused(
                    RefuseReason.PREV_MISMATCH,
                    "expected ${plan.previousValue}, found $current",
                )
            }
        }
        val state = memory.load() ?: LogUploadMemoryState()
        val writes = when (plan.newValue) {
            ON -> onWrites(items, unreadable)
            OFF -> state.held.filter { (item, prior) -> item in unreadable || items[item] != prior }
            else -> return@withLock ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "unknown value")
        }
        // Only a value that was read is kept: an unreadable item has no old value to put back.
        val before = writes.keys.filter { it !in unreadable }.associateWith { items[it] }
        val held = if (plan.newValue == ON) before + state.held else emptyMap()
        // The memory goes to disk before the first change, so a crash can still be reverted. When it
        // cannot be written, the change still runs and the result says so.
        val saved = memory.save(state.with(LogUploadSnapshot(txn.toText(), before, state.held), held))
        val written = writeAll(dev, writes)
        val failed = written.failed
        if (plan.newValue == OFF && failed.isNotEmpty()) {
            // Keep the original values of the items that could not be put back.
            val kept = state.held.filterKeys { it in failed }
            memory.save(state.with(LogUploadSnapshot(txn.toText(), before, state.held), kept))
        }
        val after = readItems(dev) ?: return@withLock ApplyResult.Uncertain("the state cannot be read back")
        if (failed.isNotEmpty()) {
            // A part did not take. Nothing is written back: the read-back value goes to the runtime,
            // which reports the change as failed with that value. The items that did change stay held,
            // so switch-off and Restore everything put them back.
            NjLog.w(TAG, "${failed.size} item(s) could not be changed. The read-back value is ${valueOf(after)}.")
        }
        ApplyResult.Applied(valueOf(after), oldValueNotSaved = written.oldValueNotSaved || oldUnknown).savedFlag(saved)
    }

    override suspend fun verify(plan: Plan): VerifyResult {
        val observed = observe(plan.target)
        return VerifyResult.of(plan, observed)
    }

    override suspend fun revert(record: JournalRecord): RevertResult = mutex.withLock {
        val dev = device ?: return@withLock RevertResult.Unsupported
        // A memory that cannot be read holds no item values, so nothing is known to revert.
        val state = memory.load()
            ?: return@withLock RevertResult.NothingToRevert("The action memory cannot be read, so no earlier values are known.")
        val snapshot = state.snapshot(record.txnId.toText())
            ?: return@withLock RevertResult.NothingToRevert(
                "No item values are stored for txn ${record.txnId.toText()}.",
            )
        // A current state that cannot be read does not stop the revert: every stored value is written back.
        val items = readItems(dev)
        val writes = if (items == null) snapshot.items else snapshot.items.filter { (item, value) -> items[item] != value }
        val failed = writeAll(dev, writes).failed
        val held = if (failed.isEmpty()) snapshot.held else snapshot.held + state.held.filterKeys { it in failed }
        memory.save(state.copy(held = held))
        if (failed.isNotEmpty()) {
            return@withLock RevertResult.Failed("${failed.size} item(s) could not be put back")
        }
        val after = readItems(dev) ?: return@withLock RevertResult.Uncertain("the state cannot be read back")
        RevertResult.Reverted(valueOf(after))
    }

    /**
     * The writes that turn the action on: disable each enabled package, set each setting. An item in
     * [unreadable] gets its target value too, since its current value is not known.
     */
    private fun onWrites(items: Map<String, String?>, unreadable: Set<String> = emptySet()): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        for (pkg in inventory.packages) {
            val item = packageItem(pkg)
            if (item in unreadable || items[item] == PackageState.ENABLED.key) out[item] = PackageState.DISABLED.key
        }
        for (setting in inventory.settings) {
            val item = setting.item.asSettingItem()
            if (item in unreadable || items[item] != setting.target) out[item] = setting.target
        }
        return out
    }

    /** The values of the items that can be read, and the items that cannot be read. */
    private suspend fun readKnownItems(dev: LogUploadDevice): Pair<Map<String, String?>, Set<String>> {
        val out = LinkedHashMap<String, String?>()
        val unreadable = LinkedHashSet<String>()
        for (pkg in inventory.packages) {
            val state = call { dev.packageState(pkg) }
            if (state == null) unreadable += packageItem(pkg) else out[packageItem(pkg)] = state.key
        }
        for (setting in inventory.settings) {
            val item = setting.item.asSettingItem()
            val read = call { dev.readSetting(setting.namespace, setting.key) } as? SettingRead.Value
            val value = read?.value
            if (read == null || (value != null && value.length > UploadSetting.MAX_VALUE_LENGTH)) {
                unreadable += item
            } else {
                out[item] = value
            }
        }
        return out to unreadable
    }

    /** Reads every item. Null when any item cannot be read. */
    private suspend fun readItems(dev: LogUploadDevice): Map<String, String?>? {
        val out = LinkedHashMap<String, String?>()
        for (pkg in inventory.packages) {
            val state = call { dev.packageState(pkg) } ?: return null
            out[packageItem(pkg)] = state.key
        }
        for (setting in inventory.settings) {
            val read = call { dev.readSetting(setting.namespace, setting.key) } ?: return null
            if (read !is SettingRead.Value) return null
            val value = read.value
            if (value != null && value.length > UploadSetting.MAX_VALUE_LENGTH) return null
            out[setting.item.asSettingItem()] = value
        }
        return out
    }

    private fun valueOf(items: Map<String, String?>): String {
        val packagesDone = inventory.packages.all { pkg ->
            val state = items[packageItem(pkg)]
            state == PackageState.DISABLED.key || state == PackageState.NOT_INSTALLED.key
        }
        val settingsDone = inventory.settings.all { items[it.item.asSettingItem()] == it.target }
        return if (packagesDone && settingsDone) ON else OFF
    }

    /** Collects the failed items of one [writeAll] and whether the bridge could not save an old package state. */
    private class WriteOutcome {
        val failed = LinkedHashSet<String>()
        var oldValueNotSaved = false
    }

    /** Writes each item. Returns the items whose write failed or was refused, and the bridge flag. */
    private suspend fun writeAll(dev: LogUploadDevice, writes: Map<String, String?>): WriteOutcome {
        val outcome = WriteOutcome()
        for ((item, value) in writes) {
            if (!write(dev, item, value, outcome)) outcome.failed += item
        }
        return outcome
    }

    private suspend fun write(dev: LogUploadDevice, item: String, value: String?, outcome: WriteOutcome): Boolean = when {
        item.startsWith(PACKAGE_PREFIX) -> writePackage(dev, item.removePrefix(PACKAGE_PREFIX), value, outcome)
        item.startsWith(SETTING_PREFIX) -> writeSetting(dev, item.removePrefix(SETTING_PREFIX), value)
        else -> false
    }

    private suspend fun writePackage(dev: LogUploadDevice, pkg: String, value: String?, outcome: WriteOutcome): Boolean =
        when (PackageState.of(value.orEmpty())) {
            PackageState.DISABLED -> changePackage(dev, pkg, enabled = false, outcome)
            PackageState.ENABLED -> changePackage(dev, pkg, enabled = true, outcome)
            // The package was not on the phone: there is nothing to put back.
            PackageState.NOT_INSTALLED -> true
            null -> false
        }

    private suspend fun changePackage(dev: LogUploadDevice, pkg: String, enabled: Boolean, outcome: WriteOutcome): Boolean {
        val change = call { dev.setPackageEnabled(pkg, enabled) } ?: return false
        if (change.oldValueNotSaved) outcome.oldValueNotSaved = true
        return change.done
    }

    private suspend fun writeSetting(dev: LogUploadDevice, name: String, value: String?): Boolean {
        val namespace = SettingNamespace.entries.firstOrNull { name.startsWith(it.key + "/") } ?: return false
        val key = name.removePrefix(namespace.key + "/")
        if (key.isEmpty() || (value != null && value.length > UploadSetting.MAX_VALUE_LENGTH)) return false
        return call { dev.writeSetting(namespace, key, value) } == true
    }

    /** Runs one device call. A failure gives null; it never stops the action. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> call(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "A device call failed (${e::class.java.simpleName}).")
        null
    }

    companion object {
        const val ID: String = "disable_log_upload"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "package_settings"

        /** Every listed item is in the upload-off state. */
        const val ON: String = "01"

        /** At least one listed item is not in the upload-off state. */
        const val OFF: String = "00"

        private const val TAG = "NjDisableLogUpload"
        private const val PACKAGE_PREFIX = "pkg:"
        private const val SETTING_PREFIX = "set:"

        internal fun packageItem(pkg: String): String = PACKAGE_PREFIX + pkg

        private fun String.asSettingItem(): String = SETTING_PREFIX + this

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
