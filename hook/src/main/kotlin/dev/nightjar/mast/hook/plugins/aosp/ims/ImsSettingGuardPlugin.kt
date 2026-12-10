package dev.nightjar.mast.hook.plugins.aosp.ims

import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookAndroidLogSink
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import dev.nightjar.mast.hook.payload.ipc.PolicySnapshots
import nightjar.contract.v1.PolicySnapshot
import java.lang.reflect.Field

/**
 * Keeps the IMS user settings that NightJar holds (Wi-Fi calling and VoLTE) at NightJar's value in
 * the phone process: a write from any other caller that moves a held setting away from its held
 * value is dropped, and the drop is logged with its caller.
 *
 * Why: on OxygenOS the phone process itself turns Wi-Fi calling and VoLTE back on (carrier
 * customisation, airplane-mode and roaming use cases, the Quick Settings tile, the SIM settings
 * screens). Every one of these writers calls the AOSP `ImsManager` setters, and every write of the
 * stored value ends in the AOSP subscription database. So the guard hooks those AOSP choke points
 * and needs no OEM class:
 * - `ImsManager.setWfcSetting(boolean)` and `setEnhanced4gLteModeSetting(boolean)`: the persistent
 *   setters. They store the value and push it to the IMS service, so a dropped call changes nothing.
 * - `ImsManager.setWfcNonPersistent(boolean, int)`: turns Wi-Fi calling on in the IMS service
 *   without storing it. Only a turn-on is dropped while NightJar holds it off.
 * - `SubscriptionDatabaseManager.setWifiCallingEnabled(int, int)` and
 *   `setEnhanced4GModeEnabled(int, int)`: the stored values. A writer that skips `ImsManager`
 *   (a backup restore, a direct subscription property write) still stops here.
 *
 * NightJar's own writes come in through the phone service binder (`PhoneInterfaceManager`) from
 * the root helper or the app. The guard marks that thread while such a call runs, and a marked
 * write always passes, so NightJar can always apply and revert. Writes that keep the held value
 * pass too.
 *
 * - The guard holds nothing until the app's policy snapshot names holds in the entry of [ID]
 *   ([ImsGuardPolicy]). With no hold every call runs unchanged.
 * - It never writes a setting itself, never touches a call or an SMS, and never reads or writes an
 *   identity.
 * - A target that this phone does not have is marked unresolved; the other targets still work.
 */
@NjHook
class ImsSettingGuardPlugin internal constructor(
    private val targets: Targets,
    private val attach: (String) -> Unit,
    private val registerPolicy: ((PolicySnapshot) -> Unit) -> Unit,
    private val callingUid: () -> Int,
    private val slotOfSubscription: (Int) -> Int,
    private val log: (String) -> Unit,
) : HookPlugin {

    constructor() : this(
        targets = Targets(),
        attach = { id -> HookChannels.attach(id) },
        registerPolicy = { applier -> PolicySnapshots.register(applier) },
        callingUid = { android.os.Binder.getCallingUid() },
        slotOfSubscription = { subId -> android.telephony.SubscriptionManager.getSlotIndex(subId) },
        log = { message -> HookAndroidLogSink.info(message) },
    )

    /** The class names of the hook targets. Tests give their own fakes. */
    data class Targets(
        val imsManager: String = IMS_MANAGER,
        val phoneInterface: String = PHONE_INTERFACE,
        val subscriptionDatabase: String = SUBSCRIPTION_DATABASE,
    )

    override val id: String = ID

    override val scope: HookScope = HookScope.PHONE

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = apiLevel >= MIN_API

    /** The NightJar writer call that runs on this thread, as a nesting depth. 0 means none. */
    private val writerDepth = ThreadLocal<IntArray>()

    /** The binder caller uid of the phone-service call that runs on this thread, for the log. */
    private val entryUid = ThreadLocal<IntArray>()

    /** The `mPhoneId` field of each ImsManager class seen. */
    @Volatile
    private var phoneIdField: Pair<Class<*>, Field?>? = null

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        // One line in the phone process each time the holds change, so the lab can see that the
        // holds of the app arrived here (after an app restart, a phone-process restart or a push).
        registerPolicy { snapshot ->
            if (ImsGuardPolicy.apply(snapshot)) log("holds ${ImsGuardPolicy.describe(ImsGuardPolicy.current)}")
        }
        var hooked = 0
        val boolean = java.lang.Boolean.TYPE
        val int = Integer.TYPE

        // NightJar's writers first, so the mark is in place before any setter runs.
        for (name in WRITER_ENTRIES) {
            val method = sink.findMethod(targets.phoneInterface, name.first, *name.second) ?: continue
            if (sink.safeHook(method, WriterEntry())) hooked++
        }
        sink.findMethod(targets.imsManager, SET_WFC, boolean)?.let {
            if (sink.safeHook(it, ImsSetter(ImsSetting.WIFI_CALLING, sink, onlyTurnOn = false))) hooked++
        }
        sink.findMethod(targets.imsManager, SET_VOLTE, boolean)?.let {
            if (sink.safeHook(it, ImsSetter(ImsSetting.VOLTE, sink, onlyTurnOn = false))) hooked++
        }
        sink.findMethod(targets.imsManager, SET_WFC_NON_PERSISTENT, boolean, int)?.let {
            if (sink.safeHook(it, ImsSetter(ImsSetting.WIFI_CALLING, sink, onlyTurnOn = true))) hooked++
        }
        sink.findMethod(targets.subscriptionDatabase, DB_SET_WFC, int, int)?.let {
            if (sink.safeHook(it, DatabaseSetter(ImsSetting.WIFI_CALLING, sink))) hooked++
        }
        sink.findMethod(targets.subscriptionDatabase, DB_SET_VOLTE, int, int)?.let {
            if (sink.safeHook(it, DatabaseSetter(ImsSetting.VOLTE, sink))) hooked++
        }
        if (hooked > 0) attach(sink.hookId)
    }

    /** Marks the thread while a phone-service setter runs for NightJar's root helper or app. */
    private inner class WriterEntry : HookCallback {
        override fun before(call: HookCall) {
            val uid = callingUid()
            val entry = entryUid.get() ?: IntArray(1).also { entryUid.set(it) }
            entry[0] = uid
            if (uid in ImsGuardPolicy.current.writerUids) {
                val depth = writerDepth.get() ?: IntArray(1).also { writerDepth.set(it) }
                depth[0]++
            }
        }

        override fun after(call: HookCall) {
            entryUid.get()?.let { it[0] = NO_UID }
            val depth = writerDepth.get() ?: return
            if (depth[0] > 0) depth[0]--
        }
    }

    /** An `ImsManager` setter: its SIM slot is the `mPhoneId` of the manager. */
    private inner class ImsSetter(
        private val setting: ImsSetting,
        private val sink: HookSink,
        private val onlyTurnOn: Boolean,
    ) : HookCallback {
        override fun before(call: HookCall) {
            val holds = ImsGuardPolicy.current
            if (holds.held.isEmpty() || call.argCount < 1) return
            val value = call.arg(0) as? Boolean ?: return
            if (onlyTurnOn && !value) return
            val slot = phoneIdOf(call.thisObject) ?: return
            if (!blocks(holds, setting, slot, value)) return
            call.replaceResult(null)
            report(sink, setting, slot, value.toString(), holds.heldOf(setting, slot))
        }
    }

    /** A subscription database setter: argument 0 is the subscription ID, argument 1 the stored value. */
    private inner class DatabaseSetter(private val setting: ImsSetting, private val sink: HookSink) : HookCallback {
        override fun before(call: HookCall) {
            val holds = ImsGuardPolicy.current
            if (holds.held.isEmpty() || call.argCount < 2) return
            val subId = call.arg(0) as? Int ?: return
            val stored = call.arg(1) as? Int ?: return
            val slot = try {
                slotOfSubscription(subId)
            } catch (_: Throwable) {
                return
            }
            if (slot < 0) return
            // 1 is on, 0 is off; -1 (the carrier default) differs from any held value.
            val held = holds.heldOf(setting, slot) ?: return
            if (stored == (if (held) 1 else 0) || isWriter()) return
            call.replaceResult(null)
            report(sink, setting, slot, "stored:$stored", held)
        }
    }

    /** True when a write of [value] to [setting] on [slot] must be dropped. */
    private fun blocks(holds: ImsHolds, setting: ImsSetting, slot: Int, value: Boolean): Boolean {
        val held = holds.heldOf(setting, slot) ?: return false
        return value != held && !isWriter()
    }

    private fun isWriter(): Boolean = (writerDepth.get()?.get(0) ?: 0) > 0

    /** The SIM slot of an ImsManager, or null when it cannot be read. */
    private fun phoneIdOf(manager: Any?): Int? {
        manager ?: return null
        val type = manager.javaClass
        val cached = phoneIdField
        val field = if (cached != null && cached.first == type) {
            cached.second
        } else {
            findField(type, PHONE_ID_FIELD).also { phoneIdField = type to it }
        }
        return try {
            field?.getInt(manager)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Logs one dropped write with its caller. The stack and the binder caller uid are read on the
     * hooked thread (they belong to it); the text is built and logged on the background thread.
     */
    private fun report(sink: HookSink, setting: ImsSetting, slot: Int, value: String, held: Boolean?) {
        val frames = Throwable().stackTrace
        val uid = entryUid.get()?.get(0) ?: NO_UID
        sink.background {
            val caller = callerOf(frames)
            val from = if (uid == NO_UID) "in-process" else "uid=$uid"
            log("blocked ${setting.wire} slot=$slot value=$value held=$held caller=$caller from=$from")
        }
    }

    internal companion object {
        const val ID: String = "aosp_ims_setting_guard"
        const val MIN_API: Int = 34

        const val IMS_MANAGER: String = "com.android.ims.ImsManager"
        const val PHONE_INTERFACE: String = "com.android.phone.PhoneInterfaceManager"
        const val SUBSCRIPTION_DATABASE: String = "com.android.internal.telephony.subscription.SubscriptionDatabaseManager"

        const val SET_WFC: String = "setWfcSetting"
        const val SET_VOLTE: String = "setEnhanced4gLteModeSetting"
        const val SET_WFC_NON_PERSISTENT: String = "setWfcNonPersistent"
        const val DB_SET_WFC: String = "setWifiCallingEnabled"
        const val DB_SET_VOLTE: String = "setEnhanced4GModeEnabled"
        const val PHONE_ID_FIELD: String = "mPhoneId"

        /** The phone-service setters that NightJar's root helper calls, with their parameter types. */
        val WRITER_ENTRIES: List<Pair<String, Array<Any>>> = listOf(
            "setVoWiFiSettingEnabled" to arrayOf(Integer.TYPE, java.lang.Boolean.TYPE),
            "setAdvancedCallingSettingEnabled" to arrayOf(Integer.TYPE, java.lang.Boolean.TYPE),
            "setVoWiFiNonPersistent" to arrayOf(Integer.TYPE, java.lang.Boolean.TYPE, Integer.TYPE),
        )

        const val NO_UID: Int = -1

        /** Frames of the hook machinery and of the hooked setters themselves: the caller is past them. */
        private val SKIPPED_PREFIXES = listOf(
            "dalvik.", "java.", "kotlin.", "android.os.", "de.robv.", "org.lsposed.", "io.github.libxposed.",
            "LSPHooker", "J.", "dev.nightjar.mast.hook.", IMS_MANAGER, SUBSCRIPTION_DATABASE,
            "com.android.internal.telephony.subscription.SubscriptionManagerService", "android.telephony.SubscriptionManager",
            "com.android.internal.telephony.ISub",
        )

        /** The first frame outside the hook machinery and the setters, as `class.method`, or `unknown`. */
        fun callerOf(frames: Array<StackTraceElement>): String {
            val frame = frames.firstOrNull { f -> SKIPPED_PREFIXES.none { f.className.startsWith(it) } } ?: return "unknown"
            return "${frame.className}.${frame.methodName}"
        }

        private fun findField(type: Class<*>, name: String): Field? {
            var current: Class<*>? = type
            while (current != null) {
                try {
                    return current.getDeclaredField(name).also { it.isAccessible = true }
                } catch (_: NoSuchFieldException) {
                    current = current.superclass
                } catch (_: Throwable) {
                    return null
                }
            }
            return null
        }
    }
}
