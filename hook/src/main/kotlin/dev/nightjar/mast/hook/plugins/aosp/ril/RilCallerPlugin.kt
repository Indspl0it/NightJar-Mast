package dev.nightjar.mast.hook.plugins.aosp.ril

import android.os.Binder
import android.os.Process
import android.os.SystemClock
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.HookTargetData
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import dev.nightjar.mast.hook.payload.ipc.HostContext
import dev.nightjar.mast.hook.payload.ipc.PolicySnapshots
import nightjar.contract.v1.ModemClientSeen
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PolicySnapshot
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * A vendor radio request path in the phone process.
 *
 * @property className The class that sends the requests.
 * @property channel The channel that the event names.
 * @property methodNames The request methods. Null means every public instance method of the class
 *   except the binder plumbing in [PLUMBING].
 */
internal data class RilTarget(
    val className: String,
    val channel: ModemClientSeen.Channel,
    val methodNames: Set<String>? = null,
) {
    /** The request methods that [owner] declares, sorted by name and capped at [MAX_METHODS]. */
    fun select(owner: Class<*>): List<Method> = owner.declaredMethods.asSequence()
        .filter { m ->
            val mods = m.modifiers
            val wanted = if (methodNames == null) m.name !in PLUMBING else m.name in methodNames
            wanted && Modifier.isPublic(mods) && !Modifier.isStatic(mods) && !Modifier.isAbstract(mods) &&
                !m.isSynthetic && !m.isBridge
        }
        .sortedWith(compareBy<Method> { it.name }.thenBy { it.parameterTypes.size })
        .take(MAX_METHODS)
        .toList()

    companion object {
        /** Binder methods of a generated interface proxy that send no radio request. */
        val PLUMBING: Set<String> = setOf(
            "asBinder",
            "getInterfaceDescriptor",
            "getInterfaceVersion",
            "getInterfaceHash",
            "setCallback",
            "setCarrierIdentifierCallback",
            "setResponseFunctions",
            "equals",
            "hashCode",
            "toString",
        )

        /** Most methods that one target hooks. */
        const val MAX_METHODS: Int = 128
    }
}

/**
 * Attributes vendor radio requests to the app that caused them.
 *
 * In the phone process the plug-in hooks the framework OEM raw request binder entry in
 * `PhoneInterfaceManager`, Android 14 only. That class is part of the framework, so it is built in.
 *
 * Vendor classes are never built in. The device profile names them (item [TUNNEL_ITEM] of the
 * tunnel plug-in, as `Class#method` names), and the plug-in hooks them when the names arrive in the
 * policy entry. The Qualcomm message tunnel plug-in uses the same audit for the binder entry of
 * `IQcrilMsgTunnel`: the QcRilHook client of an app calls it over binder, so the binder caller is
 * that app. A name whose class is not in the process is reported as unresolved in the manifest.
 *
 * The profile also lists the expected callers: the parameter [KNOWN_APP_IDS_ITEM] replaces
 * [RilKnownCallers].
 *
 * In each hooked call it reads the binder caller of the current thread. A call that runs on a
 * binder thread for another app carries that app's UID and PID. A call that the hosting process
 * makes on its own threads carries that process's UID and is never reported. When the caller is
 * not on the profile's list ([RilKnownCallers]), the plug-in sends a `ModemClientSeen` event with
 * the caller's UID, PID and package name. It never reads or sends request contents.
 *
 * Only binder entries are hooked: only on a binder entry is the caller the app. The client side of
 * the radio HAL is not hooked. The phone calls it from its own Handler threads, so the binder
 * caller there is the phone itself, never the app that started the request.
 *
 * Where the tunnel runs: the message tunnel service is its own package,
 * `com.qualcomm.qcrilmsgtunnel`, with its own class loader. On the reference phone it runs in the
 * `com.qti.phone` process, not in `com.android.phone`. So its target is in a plug-in of its own
 * scope, which gets that package's class loader wherever the package runs.
 *
 * Observation only: the hook never changes an argument or a result, so a hook failure leaves the
 * request untouched.
 */
@NjHook
class RilCallerPlugin internal constructor(
    private val targets: List<RilTarget>,
    private val callerIds: () -> Caller,
    private val ownUid: () -> Int,
    private val packageNameOf: (Int) -> String,
    private val attach: (String) -> Unit,
    private val send: (NormalizedEvent) -> Unit,
    private val nanoClock: () -> Long,
    private val elapsedNanos: () -> Long,
    private val wallMillis: () -> Long,
    override val id: String = ID,
    override val scope: HookScope = HookScope.PHONE,
    /** The policy parameter with the `Class#method` names of the binder entries, or null for none. */
    private val dataItem: String? = null,
    private val registerPolicy: ((PolicySnapshot) -> Unit) -> Unit = { applier -> PolicySnapshots.register(applier) },
) : HookPlugin {

    constructor() : this(DEFAULT_TARGETS, ID, HookScope.PHONE)

    /** The plug-in with the Android caller, clock and channel, for [targets] in [scope]. */
    internal constructor(targets: List<RilTarget>, id: String, scope: HookScope, dataItem: String? = null) : this(
        targets = targets,
        callerIds = { Caller(Binder.getCallingUid(), Binder.getCallingPid()) },
        ownUid = Process::myUid,
        packageNameOf = ::packageNameForUid,
        attach = { hookId -> HookChannels.attach(hookId) },
        send = { event -> HookChannels.send(event) },
        nanoClock = System::nanoTime,
        elapsedNanos = SystemClock::elapsedRealtimeNanos,
        wallMillis = System::currentTimeMillis,
        id = id,
        scope = scope,
        dataItem = dataItem,
    )

    private val data = HookTargetData(id)

    /** The names that were last hooked, so a repeated snapshot with the same names does nothing. */
    private var hookedNames: List<String>? = null

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = true

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        val audit = RilCallerAudit(ownUid(), nanoClock, elapsedNanos, wallMillis)
        // The applier only copies the data and queues the work: it runs on a binder thread.
        registerPolicy { snapshot ->
            data.apply(snapshot)
            sink.background { applyData(classLoader, sink, audit) }
        }
        var hooked = 0
        for (target in targets) {
            // A missing class is normal: each path exists only on some phones and Android versions.
            val owner = loadQuietly(classLoader, target.className) ?: continue
            hooked += hookTarget(sink, audit, target, owner)
        }
        if (hooked > 0) {
            attach(sink.hookId)
        } else if (targets.isNotEmpty()) {
            sink.markUnresolved(TARGET_LABEL, "no vendor request path in this process")
        }
    }

    /** Takes the expected callers and the binder entry names from the profile data. */
    private fun applyData(classLoader: ClassLoader, sink: HookSink, audit: RilCallerAudit) {
        val appIds = data.values(KNOWN_APP_IDS_ITEM).mapNotNull { it.toIntOrNull() }
        if (appIds.isNotEmpty()) RilKnownCallers.replace(appIds)
        val item = dataItem ?: return
        val names = data.values(item)
        synchronized(this) {
            if (names == hookedNames) return
            hookedNames = names
        }
        if (names.isEmpty()) {
            if (data.received) sink.markUnresolved("$id.$item", "the device profile names no request entry")
            return
        }
        // One target for each class, with all of its method names.
        val methodsOf = LinkedHashMap<String, MutableSet<String>>()
        for (name in names) {
            val (className, methodName) = HookTargetData.parseTarget(name)
            if (methodName == null) {
                sink.markUnresolved(name, "not a Class#method name")
                continue
            }
            methodsOf.getOrPut(className) { LinkedHashSet() } += methodName
        }
        var hooked = 0
        for ((className, methods) in methodsOf) {
            val owner = loadQuietly(classLoader, className)
            if (owner == null) {
                sink.markUnresolved(className, "class not found in this process")
                continue
            }
            val target = RilTarget(className, ModemClientSeen.Channel.CHANNEL_OEM_HOOK, methods)
            val count = hookTarget(sink, audit, target, owner)
            if (count == 0) sink.markUnresolved(className, "none of the named methods is public in this class")
            hooked += count
        }
        if (hooked > 0) attach(sink.hookId)
    }

    /** Hooks the request methods of [target] in [owner]. Returns how many hooks were installed. */
    private fun hookTarget(sink: HookSink, audit: RilCallerAudit, target: RilTarget, owner: Class<*>): Int {
        val methods = try {
            target.select(owner)
        } catch (e: LinkageError) {
            sink.markUnresolved(target.className, "methods do not load: ${e.javaClass.simpleName}")
            return 0
        } catch (e: SecurityException) {
            sink.markUnresolved(target.className, "methods not readable")
            return 0
        }
        var hooked = 0
        for (method in methods) {
            val callback = RequestCallback(sink, audit, target.channel, "${owner.simpleName}.${method.name}")
            if (sink.safeHook(method, callback)) hooked++
        }
        return hooked
    }

    private inner class RequestCallback(
        private val sink: HookSink,
        private val audit: RilCallerAudit,
        private val channel: ModemClientSeen.Channel,
        private val request: String,
    ) : HookCallback {
        override fun before(call: HookCall) {
            // Read the caller on the hooked thread: the background thread has no binder caller.
            val caller = callerIds()
            if (!audit.shouldReport(caller, channel, request)) return
            sink.background {
                val name = try {
                    packageNameOf(caller.uid)
                } catch (_: RuntimeException) {
                    ""
                }
                send(audit.event(caller, channel, name))
            }
        }
    }

    internal companion object {
        const val ID: String = "aosp_ril_caller"
        const val TARGET_LABEL: String = "vendor radio request path"

        const val PHONE_INTERFACE_MANAGER: String = "com.android.phone.PhoneInterfaceManager"

        /** The policy parameter with the expected caller app IDs, joined with `|`. */
        const val KNOWN_APP_IDS_ITEM: String = "known_app_ids"

        /** Id of the tunnel caller audit, which loads only in the message tunnel scope. */
        const val TUNNEL_ID: String = "aosp_ril_tunnel_caller"

        /** The device profile item of the tunnel plug-in with the `Class#method` names of its binder entries. */
        const val TUNNEL_ITEM: String = "tunnel_entry"

        /** The phone process targets: the framework binder entry, on which the caller is the app. */
        val DEFAULT_TARGETS: List<RilTarget> = listOf(
            RilTarget(
                PHONE_INTERFACE_MANAGER,
                ModemClientSeen.Channel.CHANNEL_OEM_HOOK,
                setOf("invokeOemRilRequestRaw"),
            ),
        )

        /** Loads [name] without running its static initializer, or returns null when it is absent. */
        fun loadQuietly(classLoader: ClassLoader, name: String): Class<*>? = try {
            Class.forName(name, false, classLoader)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        } catch (_: SecurityException) {
            null
        }

        /** The package name (or shared user name) for [uid], or an empty string. */
        fun packageNameForUid(uid: Int): String = try {
            HostContext.find()?.packageManager?.getNameForUid(uid).orEmpty()
        } catch (_: RuntimeException) {
            ""
        }
    }
}
