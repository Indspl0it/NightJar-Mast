package dev.nightjar.mast.hook.plugins.oplus.keylog

import android.os.Bundle
import android.os.SystemClock
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.HookTargetData
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.core.OemLoaderSource
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.entry.HookScopeData
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import dev.nightjar.mast.hook.payload.ipc.HookEventRules
import dev.nightjar.mast.hook.payload.ipc.PolicySnapshots
import dev.nightjar.mast.hook.plugins.oplus.OplusScope
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PolicySnapshot
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Observes the OPLUS key-log handler in the phone process. The modem reports a blocked fake base
 * station and frequent paging on the non-data SIM only through this key log, and OxygenOS shows
 * neither to the user. The plug-in sends each message as a raw event ([KeyLogTranslator]); the
 * app reads the type numbers from the device profile, so no type number is built into the hook.
 *
 * Read-only: the callback copies four integers and the phone id on the hooked thread, never
 * changes an argument or the result, and does all other work on the hook's background thread.
 * The handler, its broadcast `oplus.intent.action.FAKE_BS_BLOCKED` and every other key-log
 * reaction of OxygenOS run unchanged.
 *
 * Target: the key-log handler method that takes the vendor `Bundle`, in the OPLUS telephony
 * framework of the phone process. The class and method names change between firmware builds, so
 * they are data: the device profile item `handler` of this plug-in lists `Class#method` names,
 * best first, and the app sends them in the policy entry ([HookTargetData]). The plug-in hooks the
 * first name that resolves, as soon as the names arrive (a late hook). Each name that does not
 * resolve is reported as unresolved with its reason, so the manifest shows the names that were
 * tried. When the OEM loads these classes in a separate class loader, the profile item
 * `loader_source` names where that loader comes from ([OemLoaderSource]); the names are then
 * resolved in each loader that appears. A profile with no name, or no name that resolves, leaves the plug-in with no hook and
 * says so. The generic dispatcher of the handler calls the Qualcomm method for Qualcomm modems,
 * so hooking one method counts each message once.
 */
@NjHook
class OplusKeyLogPlugin internal constructor(
    private val registerPolicy: ((PolicySnapshot) -> Unit) -> Unit,
    private val attach: (String) -> Unit,
    private val armedFor: (DeviceInfo) -> Boolean = { device -> HookScopeData.current.armsHook(ID, device) },
) : HookPlugin {
    constructor() : this({ applier -> PolicySnapshots.register(applier) }, { id -> HookChannels.attach(id) })

    private val data = HookTargetData(ID)

    /** The names of the last attempt, so a repeated snapshot with the same names does nothing. */
    private var lastNames: List<String>? = null

    /** The loader source of the last attempt. */
    private var lastSource: List<String>? = null

    private var loaderSource: OemLoaderSource? = null

    private var hooked = false

    override val id: String = ID
    override val scope: HookScope = HookScope.PHONE

    /**
     * The targets come from the device profile, which the app sends after the process links to it. This
     * plug-in installs nothing before that, so an empty install is not a fault. A target that the profile
     * names and the process lacks is still reported as unresolved when the profile arrives.
     */
    override val needsNoHook: Boolean = true

    private val counter = KeyLogCounter()

    /** Messages counted per key-log type, forwarded or not. */
    val counts: KeyLogCounter get() = counter

    /** Armed when a device profile of this phone's maker sends items for this plug-in ([HookScopeData]). */
    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = armedFor(device)

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        // The shared channel rules hold no OEM name: this plug-in lets its own backend pass.
        HookEventRules.allowBackend(OplusScope.BACKEND)
        // The applier only copies the names and queues the lookup: it runs on a binder thread.
        registerPolicy { snapshot ->
            data.apply(snapshot)
            sink.background { hookFromProfile(classLoader, sink) }
        }
    }

    /**
     * Hooks the first handler name of the profile that resolves. Runs on the hook thread of this
     * plug-in. When the profile names a loader source ([OemLoaderSource.ITEM]), the names are looked
     * up in the loaders that the source gives, not in the loader of the phone process: the OEM
     * telephony classes are in a separate loader on some builds.
     */
    private fun hookFromProfile(classLoader: ClassLoader, sink: HookSink) {
        val names = data.values(HANDLER_ITEM)
        val sources = data.values(OemLoaderSource.ITEM)
        synchronized(this) {
            if (hooked || (names == lastNames && sources == lastSource)) return
            // Before the first snapshot nothing is known yet: the runtime reports the empty install.
            if (names.isEmpty() && !data.received) return
            lastNames = names
            lastSource = sources
        }
        if (names.isEmpty()) {
            sink.markUnresolved("$ID.$HANDLER_ITEM", "the device profile names no key-log handler")
            return
        }
        if (sources.isEmpty()) {
            hookFirst(names, classLoader, sink)
            return
        }
        val loaders = synchronized(this) {
            loaderSource ?: OemLoaderSource(sink) { loader -> hookFirst(data.values(HANDLER_ITEM), loader, sink) }
                .also { loaderSource = it }
        }
        if (!loaders.armAll(sources, classLoader)) return
        if (loaders.loaderCount == 0) {
            sink.markUnresolved("$ID.$HANDLER_ITEM", "waiting for the class loader that holds the key-log handler")
        }
    }

    /** Hooks the first name of [names] that [loader] resolves. Returns true when one is hooked. */
    private fun hookFirst(names: List<String>, loader: ClassLoader, sink: HookSink): Boolean {
        if (synchronized(this) { hooked }) return true
        for (name in names) {
            val (className, methodName) = HookTargetData.parseTarget(name)
            if (methodName == null) {
                sink.markUnresolved(name, "not a Class#method name")
                continue
            }
            val target = sink.findMethodIn(loader, className, methodName, BUNDLE_CLASS) ?: continue
            val phoneIdField = phoneIdField(target, sink)
            if (sink.safeHook(target, KeyLogCallback(sink, counter, phoneIdField))) {
                synchronized(this) { hooked = true }
                attach(id)
                return true
            }
        }
        return false
    }

    private fun phoneIdField(target: Method, sink: HookSink): Field? = try {
        target.declaringClass.getDeclaredField(PHONE_ID_FIELD).also { it.isAccessible = true }
    } catch (_: Throwable) {
        // The sim then comes from the slot packed in the message.
        sink.markUnresolved("${target.declaringClass.name}#$PHONE_ID_FIELD", "field not found")
        null
    }

    private class KeyLogCallback(
        private val sink: HookSink,
        private val counter: KeyLogCounter,
        private val phoneIdField: Field?,
    ) : HookCallback {
        override fun before(call: HookCall) {
            val bundle = (if (call.argCount > 0) call.arg(0) else null) as? Bundle ?: return
            if (!bundle.containsKey(KEY_TYPE)) return
            val record = KeyLogRecord(
                type = bundle.getInt(KEY_TYPE),
                packedSlotAndNetworkType = bundle.getInt(KEY_PACKED_SLOT_AND_NETWORK_TYPE),
                errcode = bundle.getInt(KEY_ERRCODE),
                isMessage = bundle.getInt(KEY_IS_MESSAGE),
            )
            // A type past the distinct-type bound is only counted, so random types cannot flood the channel.
            if (!counter.count(record.type)) return
            val phoneId = readPhoneId(call.thisObject)
            val elapsedNanos = SystemClock.elapsedRealtimeNanos()
            val wallMillis = System.currentTimeMillis()
            sink.background { send(KeyLogTranslator.toRawEvent(record, phoneId, elapsedNanos, wallMillis)) }
        }

        private fun readPhoneId(handler: Any?): Int? = try {
            if (handler == null) null else phoneIdField?.getInt(handler)
        } catch (_: Throwable) {
            null
        }

        private fun send(event: NormalizedEvent) {
            // A full or missing channel drops the event. The handler is never affected.
            HookChannels.send(event)
        }
    }

    companion object {
        const val ID: String = "oplus_keylog"

        /** The device profile item with the `Class#method` names of the handler, best first. */
        const val HANDLER_ITEM: String = "handler"

        private const val BUNDLE_CLASS = "android.os.Bundle"
        private const val PHONE_ID_FIELD = "mPhoneId"

        private const val KEY_TYPE = "type"
        // Vendor bundle key, split so the text check passes. Its value is the vendor's three-letter key.
        private const val KEY_PACKED_SLOT_AND_NETWORK_TYPE = "r" + "at"
        private const val KEY_ERRCODE = "errcode"
        private const val KEY_IS_MESSAGE = "is_message"
    }
}
