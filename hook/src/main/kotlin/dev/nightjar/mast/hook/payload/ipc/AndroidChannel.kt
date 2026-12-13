package dev.nightjar.mast.hook.payload.ipc

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.os.UserManager
import de.robv.android.xposed.XposedBridge
import dev.nightjar.mast.hook.core.HookProcess
import dev.nightjar.mast.hook.ipc.IHookControl
import dev.nightjar.mast.hook.ipc.IHookSession
import dev.nightjar.mast.hook.ipc.IHookSink
import dev.nightjar.mast.hook.payload.confirm.ConfirmChannel
import dev.nightjar.mast.hook.payload.confirm.ConfirmTransport
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * The hook channel of this process, wired to Android. Plug-ins call [attach] when they install
 * and [send] from their background thread. Both never throw. JVM tests never load this object:
 * they build a [HookChannel] with fakes.
 */
internal object HookChannels {
    private val lazyChannel = lazy { create() }
    private val channel: HookChannel get() = lazyChannel.value

    @Volatile
    private var sinkBinder: AndroidSinkBinder? = null

    /**
     * The process can reach the app now: the system is ready (system server) or the Application
     * exists (any other process). Binds once when the channel waits. Does nothing before a plug-in
     * attached, because then the channel was never made and has nothing to send. Never throws.
     */
    fun availableNow() {
        try {
            if (lazyChannel.isInitialized()) sinkBinder?.availableNow()
        } catch (_: Throwable) {
            // The channel's own guard handles the rest.
        }
    }

    private val sessionListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val drainedListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /**
     * Calls [listener] when the event buffer is empty again after it dropped events. The channel
     * has room again, so work that lost an event (the health manifest) sends it now. It runs on
     * the channel thread, so it must return fast.
     */
    fun onDrained(listener: () -> Unit) {
        drainedListeners += listener
    }

    /**
     * Calls [listener] each time a new app session opens (the app linked and registered this
     * process). It runs on the channel thread, so it must return fast. It is the event for work
     * that the app needs at each connect, such as the manifest and the kill switch properties.
     */
    fun onSession(listener: () -> Unit) {
        sessionListeners += listener
    }

    private fun notifySession() {
        for (listener in sessionListeners) {
            try {
                listener()
            } catch (_: Throwable) {
                // One listener never stops the others.
            }
        }
    }

    fun attach(hookId: String): Boolean = try {
        channel.attach(hookId)
    } catch (_: Throwable) {
        false
    }

    fun send(event: NormalizedEvent): SendResult = try {
        channel.send(event)
    } catch (_: Throwable) {
        SendResult.FAILED
    }

    private fun create(): HookChannel {
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "nj-hook-ipc").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
        val identity = AndroidPackageIdentity(HostContext::find) {
            ModuleApk.pathOf(HookChannels::class.java.classLoader)
        }
        val policy = CallerPolicy(identity)
        val systemServer = HostContext.processName() == ProcessNameRules.SYSTEM_SERVER
        val dispatcher = ControlDispatcher(
            isAllowedCaller = policy::isAllowedCaller,
            handler = ProcessControlHandler(HookProcess.switches),
        )
        // Only the system server answers relay requests. Every other process asks.
        val sinkBinder = AndroidSinkBinder(
            HostContext::find,
            executor,
            HookControlBinder(dispatcher),
            useRelay = !systemServer,
            onVouch = policy::vouch,
            onUnvouch = policy::clearVouch,
            // The system server loads the module before the activity service exists. A bind then
            // fails, so it waits for the system-ready event (ProcessReadyPlugin).
            systemReady = { !systemServer || systemServicesPublished() },
        )
        this.sinkBinder = sinkBinder
        // The announce of the app is an event that links the system server's channel again.
        val relayHost = if (systemServer) SinkRelayHost({ identity.appUid() }, sinkBinder::availableNow) else null
        sinkBinder.relayHost = relayHost
        return HookChannel(
            processName = HostContext.processName(),
            binder = sinkBinder,
            isPeerTrusted = policy::isTrustedApp,
            scheduler = ExecutorChannelScheduler(executor),
            calls = ThreadCallRunner("nj-hook-ipc-call"),
            reporter = HookProcess.reports,
            onDisconnected = {
                relayHost?.clear()
                try {
                    // Every held operation passes through, and new requests pass through.
                    ConfirmChannel.onAppLost()
                } finally {
                    // Answers of commands from the lost app are dropped.
                    HookCommands.router.onAppLost()
                }
            },
            onDrained = {
                for (listener in drainedListeners) {
                    try {
                        listener()
                    } catch (_: Throwable) {
                        // One listener never stops the others.
                    }
                }
            },
            onConnected = { endpoint ->
                // One line per app session, so the log shows each link again after an app restart.
                try {
                    XposedBridge.log("NightJar hook: process ${HostContext.processName()} registered with the app.")
                } catch (_: Throwable) {
                    // Logging is best effort.
                }
                // The system server shares its link with the processes that cannot see the app.
                (endpoint as? AidlSinkEndpoint)?.let { relayHost?.publish(it.sinkBinder) }
                notifySession()
                ConfirmChannel.onAppConnected(ConfirmTransport(endpoint::onConfirmRequest))
                HookCommands.router.onAppConnected(CommandResultSink(endpoint::onCommandResult))
            },
        )
    }

    /** App sessions since the process started. A new value means a new app session. Never throws. */
    fun connections(): Long = try {
        channel.connections
    } catch (_: Throwable) {
        0L
    }
}

/**
 * True when the activity and package services are published in the service manager. The system
 * server publishes them after the module loads. Never throws; unknown reads as not ready.
 */
internal fun systemServicesPublished(): Boolean = try {
    val manager = Class.forName("android.os.ServiceManager")
    val get = manager.getMethod("getService", String::class.java)
    get.invoke(null, "activity") != null && get.invoke(null, "package") != null
} catch (_: Throwable) {
    false
}

/** Finds a context of the hooked process for bindService() and the PackageManager. */
internal object HostContext {
    private const val SYSTEM_SERVER = "system_server"

    /**
     * The process's Application, or the system context inside system_server, which has no
     * Application. Returns null early in process start, before the Application exists. The
     * channel then tries again later.
     */
    fun find(): Context? = try {
        val activityThread = Class.forName("android.app.ActivityThread")
        val application = activityThread.getMethod("currentApplication").invoke(null) as? Context
        application ?: if (processName() == SYSTEM_SERVER) {
            val thread = activityThread.getMethod("currentActivityThread").invoke(null)
            thread?.let { activityThread.getMethod("getSystemContext").invoke(it) as? Context }
        } else {
            null
        }
    } catch (_: Throwable) {
        null
    }

    @Volatile
    private var cachedName: String? = null

    /**
     * The name of this process. Application.getProcessName() is empty in the system server, so
     * ActivityThread.currentProcessName() comes next, then [ProcessNameRules]. A non-empty name
     * never changes, so it is kept.
     */
    fun processName(): String {
        cachedName?.let { return it }
        val fromApplication = try {
            Application.getProcessName()
        } catch (_: Throwable) {
            null
        }
        val fromThread = try {
            Class.forName("android.app.ActivityThread").getMethod("currentProcessName").invoke(null) as? String
        } catch (_: Throwable) {
            null
        }
        val name = ProcessNameRules.resolve(listOf(fromApplication, fromThread), Process.myUid())
        if (name.isNotEmpty()) cachedName = name
        return name
    }
}

/** Binds to the app's HookSinkService. The service connection callbacks run on [callbackExecutor]. */
internal class AndroidSinkBinder(
    private val context: () -> Context?,
    private val callbackExecutor: Executor,
    private val control: IHookControl,
    useRelay: Boolean = false,
    private val onVouch: (Int) -> Unit = {},
    private val onUnvouch: () -> Unit = {},
    private val systemReady: () -> Boolean = { true },
) : SinkBinder {
    private val lock = Any()
    private var connection: ServiceConnection? = null
    private var boundContext: Context? = null

    // The last reach that the log told about. One line per change.
    private val loggedReach = java.util.concurrent.atomic.AtomicReference<AppReach?>(null)

    @Volatile
    private var listener: (() -> Unit)? = null

    @Volatile
    private var noContext = false

    private val unlockReceiverMade = java.util.concurrent.atomic.AtomicBoolean(false)

    // Hooked processes other than the system server ask the system server for the sink.
    private val relay: SinkRelayClient? = if (useRelay) SinkRelayClient { availableNow() } else null

    /** The broker of the system server. Set once after the binder is made. Null in other processes. */
    @Volatile
    var relayHost: SinkRelayHost? = null

    override fun onAvailable(listener: () -> Unit) {
        this.listener = listener
    }

    override val waitsForContext: Boolean get() = noContext

    /** Tells the channel that the app may be reachable now. Never throws. */
    fun availableNow() {
        try {
            listener?.invoke()
        } catch (_: Throwable) {
            // The channel's own guard handles the rest.
        }
    }

    override fun bind(
        onConnected: (SinkEndpoint) -> Unit,
        onSuspended: () -> Unit,
        onDisconnected: () -> Unit,
    ): Boolean {
        unbind()
        val host = context()
        if (host == null) {
            // No context yet: plug-in activity is the event that tries again.
            noContext = true
            return false
        }
        noContext = false
        if (!systemReady()) {
            // The services that a bind needs are not published yet. The system-ready hook is the
            // event that tries again. No timer.
            logReachText("the system services are not published yet. Waiting for the system-ready event.")
            return false
        }
        // The events that link later come first, so none is missed between the checks below:
        // the unlock of the user, the announce of the app, and the grant of the system server.
        listenForUnlock(host)
        relayHost?.ensureStarted(host)
        relay?.askOnce(host)
        // The user is not unlocked since boot. The app's sink service is not direct-boot aware, so
        // it cannot start. The unlock broadcast links the channel, with no timer.
        // A package lookup is NOT a gate: it is what a hiding module and package visibility filter,
        // so its answer cannot say whether the bind works. Only a locked user stops the bind.
        if (isUserLocked(host)) {
            logReach(AppReach.USER_LOCKED)
            return false
        }
        val newConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                try {
                    val sink = service?.takeIf { name?.packageName == HookIpc.APP_PACKAGE }
                        ?.let { IHookSink.Stub.asInterface(it) }
                    if (service == null || sink == null) {
                        onDisconnected()
                    } else {
                        onConnected(AidlSinkEndpoint(sink, service, control))
                    }
                } catch (_: Throwable) {
                    // Never throw into the system's connection callback.
                }
            }

            // The app process ended. The bind stays, and the system connects again when the app is back:
            // that onServiceConnected is the event that links the channel again.
            override fun onServiceDisconnected(name: ComponentName?) = notify(onSuspended)

            // A dead binding and a null binding never reconnect: they need an unbind and a new bind.
            override fun onBindingDied(name: ComponentName?) = notify(onDisconnected)

            override fun onNullBinding(name: ComponentName?) = notify(onDisconnected)

            private fun notify(callback: () -> Unit) {
                try {
                    callback()
                } catch (_: Throwable) {
                    // Never throw into the system's connection callback.
                }
            }
        }
        val intent = Intent(HookIpc.SINK_ACTION).setPackage(HookIpc.APP_PACKAGE)
        val bound = try {
            host.bindService(intent, Context.BIND_AUTO_CREATE, callbackExecutor, newConnection)
        } catch (_: Throwable) {
            false
        }
        if (bound) {
            logReach(AppReach.REACHABLE)
        } else {
            val reach = reachOf(host).takeIf { it != AppReach.REACHABLE } ?: AppReach.NOT_INSTALLED
            // The platform asks for unbindService() even when bindService() returned false.
            try {
                host.unbindService(newConnection)
            } catch (_: Throwable) {
                // Nothing was bound.
            }
            // This process cannot reach the app itself. The system server can: use the sink that it
            // granted. Without a grant the channel waits for one; the request is already sent.
            val granted = relay?.takeIf { SinkRelayRules.asksRelay(false, reach) }?.grant()
            if (granted != null && deliverRelayed(granted, onConnected, onDisconnected)) {
                logReach(AppReach.REACHABLE, viaRelay = true)
                return true
            }
            logReach(reach)
            return false
        }
        synchronized(lock) {
            connection = newConnection
            boundContext = host
        }
        return true
    }

    private fun logReachText(text: String) {
        if (!loggedSystemWait.compareAndSet(false, true)) return
        try {
            XposedBridge.log("NightJar hook: $text")
        } catch (_: Throwable) {
            // Logging is best effort.
        }
    }

    private val loggedSystemWait = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun isUserLocked(host: Context): Boolean = try {
        host.getSystemService(UserManager::class.java)?.isUserUnlocked == false
    } catch (_: Throwable) {
        false
    }

    /** Why the bind failed: a lookup that matches both direct-boot kinds. Never throws. */
    private fun reachOf(host: Context): AppReach {
        val unlocked = try {
            host.getSystemService(UserManager::class.java)?.isUserUnlocked
        } catch (_: Throwable) {
            null
        }
        val resolves = try {
            val intent = Intent(HookIpc.SINK_ACTION).setPackage(HookIpc.APP_PACKAGE)
            // Both direct-boot flags: a locked user must not look like a missing app.
            val flags = PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
            host.packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
                .isNotEmpty()
        } catch (_: Throwable) {
            null
        }
        return AppReachRules.decide(Process.myUid(), unlocked, resolves)
    }

    /** The system server gave the sink binder: connect to it as if the bind had worked. */
    private fun deliverRelayed(
        grant: SinkRelayClient.Grant,
        onConnected: (SinkEndpoint) -> Unit,
        onDisconnected: () -> Unit,
    ): Boolean = try {
        val sink = IHookSink.Stub.asInterface(grant.binder)
        if (sink == null) {
            false
        } else {
            onVouch(grant.appUid)
            onConnected(AidlSinkEndpoint(sink, grant.binder, control))
            true
        }
    } catch (_: Throwable) {
        onDisconnected()
        false
    }

    /** Registers once for the unlock of the user: the event that links a process that started locked. */
    private fun listenForUnlock(host: Context) {
        if (!unlockReceiverMade.compareAndSet(false, true)) return
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_USER_UNLOCKED) availableNow()
                }
            }
            host.registerReceiver(
                receiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                null,
                RelayThread.handler,
                Context.RECEIVER_EXPORTED,
            )
        } catch (_: Throwable) {
            unlockReceiverMade.set(false)
        }
    }

    /** One line in the Xposed log each time the reach changes. Best effort. */
    private fun logReach(reach: AppReach, viaRelay: Boolean = false) {
        val previous = loggedReach.getAndSet(reach)
        if (previous == reach) return
        // A locked user is the normal state after boot: log it only when it ends or a second state follows.
        if (reach == AppReach.USER_LOCKED) return
        val text = when (reach) {
            AppReach.REACHABLE ->
                if (viaRelay) {
                    "process ${HostContext.processName()} cannot see the app. Linking through the system server."
                } else if (previous == null) {
                    return
                } else {
                    "the app is reachable from process ${HostContext.processName()}. Linking."
                }
            AppReach.USER_LOCKED -> return
            AppReach.HIDDEN_BY_VISIBILITY ->
                "package visibility hides the app from process ${HostContext.processName()}. Waiting for the system server."
            AppReach.NOT_INSTALLED ->
                "the app is not installed for process ${HostContext.processName()}. Waiting for an app start."
        }
        try {
            XposedBridge.log("NightJar hook: $text")
        } catch (_: Throwable) {
            // Logging is best effort.
        }
    }

    override fun unbind() {
        onUnvouch()
        val (oldConnection, oldContext) = synchronized(lock) {
            val pair = connection to boundContext
            connection = null
            boundContext = null
            pair
        }
        if (oldConnection == null || oldContext == null) return
        try {
            oldContext.unbindService(oldConnection)
        } catch (_: Throwable) {
            // Already unbound.
        }
    }
}

/** [SinkEndpoint] over the IHookSink binder proxy. Binder failures become return values. */
internal class AidlSinkEndpoint(
    private val sink: IHookSink,
    private val remote: IBinder,
    private val control: IHookControl,
) : SinkEndpoint {
    @Volatile
    private var recipient: IBinder.DeathRecipient? = null

    /** The app's sink binder, for the relay of the system server. */
    val sinkBinder: IBinder get() = remote

    override fun linkToDeath(onDeath: () -> Unit): Boolean = try {
        val newRecipient = IBinder.DeathRecipient {
            try {
                onDeath()
            } catch (_: Throwable) {
                // Never throw into the binder thread.
            }
        }
        remote.linkToDeath(newRecipient, 0)
        recipient = newRecipient
        true
    } catch (_: RemoteException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    override fun isAlive(): Boolean = try {
        remote.pingBinder()
    } catch (_: Throwable) {
        false
    }

    override fun unlinkToDeath() {
        val old = recipient ?: return
        recipient = null
        try {
            remote.unlinkToDeath(old, 0)
        } catch (_: Throwable) {
            // The binder is already dead.
        }
    }

    // The session binder that register() returned. The app keys this process by it, because several
    // hooked processes can share a UID. Every call after register() goes through it.
    @Volatile
    private var session: IHookSession? = null

    override fun register(processName: String, hookIds: List<String>): Int? {
        val opened = attempt { sink.register(control, processName, hookIds.toTypedArray()) }
        session = opened
        return if (opened == null) HookIpc.REGISTER_REJECTED else HookIpc.PROTOCOL_VERSION
    }

    override fun onManifestChanged(hookIds: List<String>): Boolean =
        throughSession { it.onManifestChanged(hookIds.toTypedArray()) }

    override fun onEvent(channelSeq: Long, normalizedEvent: ByteArray): Boolean =
        throughSession { it.onEvent(channelSeq, normalizedEvent) }

    override fun onEventsDropped(droppedTotal: Long): Boolean =
        throughSession { it.onEventsDropped(droppedTotal) }

    override fun onConfirmRequest(confirmId: Long, kind: Int, details: ByteArray): Boolean =
        throughSession { it.onConfirmRequest(confirmId, kind, details) }

    override fun onCommandResult(requestId: Long, status: Int, result: ByteArray): Boolean =
        throughSession { it.onCommandResult(requestId, status, result) }

    /** A call before a successful register() reaches nothing. */
    private inline fun throughSession(call: (IHookSession) -> Unit): Boolean {
        val current = session ?: return false
        return attempt { call(current) } != null
    }

    // DeadObjectException and TransactionTooLargeException are RemoteExceptions. A
    // SecurityException or another runtime exception from the app side counts as a failed call.
    private inline fun <T> attempt(call: () -> T): T? = try {
        call()
    } catch (_: RemoteException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

/**
 * IHookControl of this process. Every call goes through [dispatcher], which checks the caller
 * first. The calls are one-way, and no exception leaves this class.
 */
internal class HookControlBinder(private val dispatcher: ControlDispatcher) : IHookControl.Stub() {
    override fun setKillSwitches(allOff: Boolean, offHookIds: Array<out String?>?) {
        guard { dispatcher.setKillSwitches(Binder.getCallingUid(), allOff, offHookIds) }
    }

    override fun setPolicySnapshot(snapshot: ByteArray?) {
        guard { dispatcher.setPolicySnapshot(Binder.getCallingUid(), snapshot) }
    }

    override fun release(confirmId: Long, allow: Boolean) {
        guard { dispatcher.release(Binder.getCallingUid(), confirmId, allow) }
    }

    override fun runCommand(requestId: Long, kind: Int, payload: ByteArray?) {
        guard { dispatcher.runCommand(Binder.getCallingUid(), requestId, kind, payload) }
    }

    private inline fun guard(call: () -> Unit) {
        try {
            call()
        } catch (_: Throwable) {
            // Nothing may reach the binder thread of the hooked process.
        }
    }
}

/** [PackageIdentity] from the PackageManager of the hooked process. */
internal class AndroidPackageIdentity(
    private val context: () -> Context?,
    private val moduleApkPath: () -> String?,
) : PackageIdentity {
    override fun appUid(): Int? = read { pm ->
        pm.getPackageUid(HookIpc.APP_PACKAGE, PackageManager.PackageInfoFlags.of(0))
    }

    override fun appCertDigests(): Set<String>? = read { pm ->
        digests(pm.getPackageInfo(HookIpc.APP_PACKAGE, signingFlags()))
    }

    override fun moduleCertDigests(): Set<String>? {
        val path = moduleApkPath() ?: return null
        return read { pm -> digests(pm.getPackageArchiveInfo(path, signingFlags())) }
    }

    private fun signingFlags(): PackageManager.PackageInfoFlags =
        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())

    /** Digests of the certificates that sign the APK contents now. Null when there are none. */
    private fun digests(info: PackageInfo?): Set<String>? =
        info?.signingInfo?.apkContentsSigners
            ?.map { ModuleApk.sha256Hex(it.toByteArray()) }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }

    private inline fun <T> read(query: (PackageManager) -> T?): T? = try {
        context()?.packageManager?.let(query)
    } catch (_: Throwable) {
        null
    }
}
