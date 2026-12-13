package dev.nightjar.mast.hook.payload.ipc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.UserHandle
import dev.nightjar.mast.hook.entry.HookScope
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.atomic.AtomicBoolean

/** One thread for the relay receivers of this process, made on first use. */
internal object RelayThread {
    private val thread: HandlerThread by lazy { HandlerThread("nj-hook-relay").apply { start() } }

    val handler: Handler by lazy { Handler(thread.looper) }
}

/**
 * The system server side of the relay (see [SinkRelayRules]). It listens for a request from a
 * hooked process and for the announce of the app, and answers through a [SinkRelayBroker]. Every
 * step runs on an event. It keeps no timer.
 *
 * Runs only in the system server. Never throws.
 *
 * @param readAppUid the UID of the app, read in the system server, which always sees the app.
 * @param onAnnounce the app announced that it started: the channel of the system server binds again.
 */
internal class SinkRelayHost(
    private val readAppUid: () -> Int?,
    private val onAnnounce: () -> Unit,
) {
    private val started = AtomicBoolean(false)

    // Set when the receivers are made, because the grant needs the system context.
    @Volatile
    private var context: Context? = null

    private val broker = SinkRelayBroker(
        object : SinkRelayBroker.Ports<IBinder> {
            override fun appUid(): Int? = readAppUid()

            override fun packagesOf(uid: Int): Array<String>? = context?.packageManager?.getPackagesForUid(uid)

            override fun isAlive(sink: IBinder): Boolean = sink.isBinderAlive

            override fun isHookedPackage(pkg: String): Boolean =
                pkg in HookScope.allPackages && systemInfoOf(pkg) != null

            override fun hookedUids(): Collection<Int> =
                HookScope.allPackages
                    .filter { it != SinkRelayRules.SYSTEM_PACKAGE }
                    .mapNotNull { systemInfoOf(it)?.uid }
                    .distinct()

            /** The application info of [pkg] when it is an installed system package, else null. */
            private fun systemInfoOf(pkg: String): ApplicationInfo? {
                val info = try {
                    context?.packageManager?.getApplicationInfo(pkg, 0)
                } catch (_: Throwable) {
                    null
                } ?: return null
                val system = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                return info.takeIf { it.flags and system != 0 }
            }

            override fun grant(uid: Int, pkg: String, sink: IBinder, appUid: Int) {
                val ctx = context ?: return
                val intent = Intent(SinkRelayRules.GRANT_ACTION).setPackage(pkg)
                intent.putExtra(
                    SinkRelayRules.EXTRA_BUNDLE,
                    Bundle().apply {
                        putBinder(SinkRelayRules.EXTRA_SINK, sink)
                        putInt(SinkRelayRules.EXTRA_APP_UID, appUid)
                    },
                )
                sendAsUser(ctx, intent, UserHandle.getUserHandleForUid(uid), SinkRelayRules.shareIdentity())
            }
        },
    )

    /**
     * `Context.sendBroadcastAsUser(Intent, UserHandle, String, Bundle)` with broadcast options is
     * a system API that the public SDK does not show, so it is called by reflection. The method
     * is looked up once. On a framework without it, no broadcast goes out: without the options the
     * receiver sees no sender identity and refuses the grant, so a plain broadcast would do nothing.
     */
    private val asUserWithOptions: java.lang.reflect.Method? by lazy {
        runCatching {
            Context::class.java.getMethod(
                "sendBroadcastAsUser",
                Intent::class.java,
                UserHandle::class.java,
                String::class.java,
                Bundle::class.java,
            )
        }.getOrNull()
    }

    private fun sendAsUser(ctx: Context, intent: Intent, user: UserHandle, options: Bundle) {
        val method = asUserWithOptions ?: return
        method.invoke(ctx, intent, user, null, options)
    }

    /** The system server's link to the app is up: every process that asked gets the sink. */
    fun publish(binder: IBinder) = broker.onSinkUp(binder)

    /** The system server's link to the app ended. */
    fun clear() = broker.onSinkDown()

    /** Makes the receivers once, with the system context. Safe to call on every bind. */
    fun ensureStarted(system: Context) {
        if (!started.compareAndSet(false, true)) return
        context = system
        try {
            listen(system, SinkRelayRules.REQUEST_ACTION) { sentFromUid -> broker.onRequest(sentFromUid) }
            listen(system, SinkRelayRules.ANNOUNCE_ACTION) { sentFromUid ->
                if (broker.isAnnounceFromApp(sentFromUid)) onAnnounce()
            }
        } catch (t: Throwable) {
            started.set(false)
            try {
                XposedBridge.log("NightJar hook: the relay could not start (${t.javaClass.simpleName})")
            } catch (_: Throwable) {
                // Logging is best effort.
            }
        }
    }

    private fun listen(system: Context, action: String, handle: (Int) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                try {
                    if (intent?.action == action) handle(sentFromUid)
                } catch (_: Throwable) {
                    // Never throw into the broadcast thread.
                }
            }
        }
        system.registerReceiver(receiver, IntentFilter(action), null, RelayThread.handler, Context.RECEIVER_EXPORTED)
    }
}

/**
 * The hooked process side of the relay. [askOnce] tells the system server that this process wants
 * the app's sink. The answer comes as a broadcast from the system UID, and only that is believed.
 * It needs no package lookup of the app. Each grant is an event for the channel. No timer.
 * Never throws.
 */
internal class SinkRelayClient(private val onGrant: () -> Unit) {
    /** The sink and the app UID of a grant. */
    class Grant(val binder: IBinder, val appUid: Int)

    @Volatile
    private var latest: Grant? = null
    private val receiverMade = AtomicBoolean(false)
    private val asked = AtomicBoolean(false)

    /** The latest grant whose binder is alive, or null. */
    fun grant(): Grant? = latest?.takeIf { it.binder.isBinderAlive }

    /**
     * Makes the grant receiver and sends the request, each once per process. The system server
     * remembers the request, so a later app start grants the sink again without a new request.
     */
    fun askOnce(host: Context) {
        try {
            if (!ensureReceiver(host)) return
            if (asked.compareAndSet(false, true)) {
                host.sendBroadcast(
                    Intent(SinkRelayRules.REQUEST_ACTION).setPackage(SinkRelayRules.SYSTEM_PACKAGE),
                    null,
                    SinkRelayRules.shareIdentity(),
                )
            }
        } catch (_: Throwable) {
            asked.set(false)
        }
    }

    private fun ensureReceiver(host: Context): Boolean {
        if (receiverMade.get()) return true
        return try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    try {
                        if (intent != null) accept(intent, sentFromUid)
                    } catch (_: Throwable) {
                        // Never throw into the broadcast thread.
                    }
                }
            }
            host.registerReceiver(
                receiver,
                IntentFilter(SinkRelayRules.GRANT_ACTION),
                null,
                RelayThread.handler,
                Context.RECEIVER_EXPORTED,
            )
            receiverMade.set(true)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun accept(intent: Intent, sentFromUid: Int) {
        if (intent.action != SinkRelayRules.GRANT_ACTION) return
        if (!SinkRelayRules.isFromSystem(sentFromUid)) return
        val bundle = intent.getBundleExtra(SinkRelayRules.EXTRA_BUNDLE) ?: return
        val binder = bundle.getBinder(SinkRelayRules.EXTRA_SINK) ?: return
        val uid = bundle.getInt(SinkRelayRules.EXTRA_APP_UID, -1)
        if (uid < 0) return
        latest = Grant(binder, uid)
        onGrant()
    }
}
