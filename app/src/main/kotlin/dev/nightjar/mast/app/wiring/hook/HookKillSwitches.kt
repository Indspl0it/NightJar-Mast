package dev.nightjar.mast.app.wiring.hook

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import dev.nightjar.mast.hook.host.HookHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.SystemCommand
import javax.inject.Provider
import javax.inject.Singleton

/** The hook kill switches that the user set: every hook off, or a list of hook ids. */
data class HookKillSwitchState(val allOff: Boolean = false, val offHookIds: Set<String> = emptySet())

/** How far a change of the kill switches got. */
enum class HookKillSwitchResult {
    /** The running hooks and the system properties both have the new switches. */
    APPLIED_AND_KEPT,

    /** The running hooks have the new switches. A property was not written, so a restart of the phone can lose them. */
    APPLIED_NOT_KEPT,
}

/**
 * The names of the kill switch properties. The hooked processes read the same names, so a switch
 * also works when the app cannot reach a process. The format:
 * - `persist.nightjar.mast.hook.disabled` is `1` when every hook is off, else empty.
 * - `persist.nightjar.mast.hook.off.<hookId>` is `1` when that hook is off, else empty.
 *
 * A hook id is lower-case letters, digits and `_`, from a letter, at most [MAX_ID_CHARS] characters.
 * One property per hook has no length limit on the number of hooks that can be off.
 */
object HookKillSwitchKeys {
    /** `1` switches every hook off. */
    const val DISABLED: String = "persist.nightjar.mast.hook.disabled"

    /** The start of the key of one hook. The hook id follows. */
    const val OFF_PREFIX: String = "persist.nightjar.mast.hook.off."

    /** The longest property key that the bridge accepts. */
    const val MAX_KEY_CHARS: Int = 92

    /** The longest hook id that has a property key. */
    const val MAX_ID_CHARS: Int = MAX_KEY_CHARS - OFF_PREFIX.length

    /** The value of a switch that is on. A switch that is off is the empty value. */
    const val ON: String = "1"

    private val HOOK_ID = Regex("[a-z][a-z0-9_]{0,63}")

    /** The property key of [hookId], or null when the id is not valid or too long for a key. */
    fun offKey(hookId: String): String? =
        if (HOOK_ID.matches(hookId) && hookId.length <= MAX_ID_CHARS) OFF_PREFIX + hookId else null
}

/**
 * The one store of the hook kill switches: the system properties of [HookKillSwitchKeys]. There is
 * no second copy in the app.
 */
interface HookKillSwitchProperties {
    /**
     * The switches in the properties for [knownHookIds], or null when they cannot be read.
     * A hook that is not in [knownHookIds] cannot be looked up: a property has no list.
     */
    suspend fun read(knownHookIds: Collection<String>): HookKillSwitchState?

    /**
     * Sets each property of [changes] (key to value; an empty value clears it) in one journal
     * transaction [txn]. False when one of them was not set.
     */
    suspend fun write(changes: Map<String, String>, txn: TxnId): Boolean
}

/**
 * [HookKillSwitchProperties] through the bridge: each change is one `SetNightjarProp` system
 * command, so the guarded writer runs it and the bridge sends the property change notice.
 * A read uses the framework property getter.
 */
class BridgeHookKillSwitchProperties(
    private val requests: () -> BridgeRequests,
    private val readProperty: (String) -> String? = { systemProperty(it) },
    private val timeoutMs: Long = TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher,
) : HookKillSwitchProperties {

    override suspend fun read(knownHookIds: Collection<String>): HookKillSwitchState? = withContext(ioDispatcher) {
        val disabled = readProperty(HookKillSwitchKeys.DISABLED) ?: return@withContext null
        val off = knownHookIds.filter { id ->
            val key = HookKillSwitchKeys.offKey(id) ?: return@filter false
            readProperty(key) == HookKillSwitchKeys.ON
        }.toSet()
        HookKillSwitchState(allOff = disabled.trim() == "1" || disabled.trim().equals("true", ignoreCase = true), offHookIds = off)
    }

    override suspend fun write(changes: Map<String, String>, txn: TxnId): Boolean {
        for ((key, value) in changes) {
            val command = SystemCommand(
                txn_id = txn.value,
                set_nightjar_prop = SystemCommand.SetNightjarProp(key = key, value_ = value),
            )
            val reply = requests().sendSystemCommand(command, timeoutMs)
            val done = reply is BridgeReply.Answered && reply.value.status == ExtStatus.EXT_STATUS_OK
            if (!done) return false
        }
        return true
    }

    companion object {
        /** The longest wait for the bridge answer of one property. */
        const val TIMEOUT_MS: Long = 10_000L

        /** The value of a system property, or null when the getter is not available. Empty when the property is not set. */
        fun systemProperty(name: String): String? = try {
            val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            get.invoke(null, name) as? String
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        }
    }
}

/**
 * The one place that changes the hook kill switches. A switch goes to the running hooks at once
 * (binder, through [apply]) and into the system properties through the bridge. The properties are
 * the only stored copy: [kept] only remembers what the properties hold now, to send the difference.
 * [restore] reads them after a restart of the app, because the hub keeps its copy in memory only.
 *
 * A tap of the user is never limited: the change reaches the running hooks even when the
 * properties cannot be written. The result says what did not persist.
 *
 * @param knownHookIds The hook ids that a restore looks up.
 * @param newTxn Makes the transaction ID of one property write. The caller never supplies one.
 * @param apply Sets the switches on the hub and every hooked process.
 */
class HookKillSwitchController(
    private val properties: HookKillSwitchProperties,
    private val knownHookIds: () -> Set<String>,
    private val newTxn: () -> TxnId,
    private val apply: (allOff: Boolean, offHookIds: Collection<String>) -> Unit,
) {
    /** One change at a time: a restore that reads old properties never overwrites a newer switch. */
    private val mutex = Mutex()

    /** What the properties hold, as far as this controller wrote or read it. */
    private var kept = HookKillSwitchState()

    /** Applies [state] to the running hooks, then stores the difference in the properties. */
    suspend fun set(state: HookKillSwitchState): HookKillSwitchResult = mutex.withLock {
        apply(state.allOff, state.offHookIds)
        val changes = LinkedHashMap<String, String>()
        var storable = true
        if (state.allOff != kept.allOff) changes[HookKillSwitchKeys.DISABLED] = if (state.allOff) HookKillSwitchKeys.ON else ""
        for (id in (kept.offHookIds + state.offHookIds)) {
            val on = id in state.offHookIds
            if (on == (id in kept.offHookIds)) continue
            val key = HookKillSwitchKeys.offKey(id)
            if (key == null) storable = false else changes[key] = if (on) HookKillSwitchKeys.ON else ""
        }
        val written = changes.isEmpty() || properties.write(changes, newTxn())
        if (written) kept = HookKillSwitchState(state.allOff, state.offHookIds.filter { HookKillSwitchKeys.offKey(it) != null }.toSet())
        if (written && storable) HookKillSwitchResult.APPLIED_AND_KEPT else HookKillSwitchResult.APPLIED_NOT_KEPT
    }

    /** Sends the switches of the properties to the hub. Nothing is sent when they cannot be read. */
    suspend fun restore() = mutex.withLock {
        val state = properties.read(knownHookIds()) ?: return@withLock
        kept = state
        apply(state.allOff, state.offHookIds)
    }
}

/** Binds the kill switch controller and sends the stored switches to the hub at start. */
@Module
@InstallIn(SingletonComponent::class)
object HookKillSwitchWiringModule {
    @Provides
    @Singleton
    fun hookKillSwitchProperties(
        bridge: Provider<BridgeRequests>,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): HookKillSwitchProperties = BridgeHookKillSwitchProperties({ bridge.get() }, ioDispatcher = ioDispatcher)

    @Provides
    @Singleton
    fun hookKillSwitchController(
        @ApplicationContext context: Context,
        properties: HookKillSwitchProperties,
        link: Provider<HookHubLink>,
    ): HookKillSwitchController {
        // Without the context every caller check of the hub fails. Attaching again is safe.
        HookHost.attach(context)
        return HookKillSwitchController(
            properties,
            knownHookIds = { HookHubLink.HOOK_IDS.values.toSet() + link.get().hookStatuses.value.keys },
            newTxn = { TxnIdSource.PROCESS.next(System.currentTimeMillis()) },
            apply = { allOff, ids -> HookHost.hub.setKillSwitches(allOff, ids) },
        )
    }

    @Provides
    @IntoSet
    fun hookKillSwitchTask(
        controller: Provider<HookKillSwitchController>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "hook_kill_switches"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            scope.launch { controller.get().restore() }
        }
    }
}
