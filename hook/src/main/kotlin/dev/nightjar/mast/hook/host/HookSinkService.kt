package dev.nightjar.mast.hook.host

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import dev.nightjar.mast.hook.ipc.IHookControl
import dev.nightjar.mast.hook.ipc.IHookSession
import dev.nightjar.mast.hook.ipc.IHookSink
import dev.nightjar.mast.hook.payload.ipc.ModuleApk

/**
 * The app's process-wide hook hub. The sink service and the app's Hilt module use the same
 * instance. [attach] gives it the app context for the PackageManager; until then every caller
 * check fails, so no hooked process is accepted.
 */
object HookHost {
    @Volatile
    private var context: Context? = null

    /** The hub of this app process. */
    val hub: HookHub by lazy {
        HookHub(
            policy = SinkCallerPolicy(AndroidPeerIdentity { context }),
            nanos = SystemClock::elapsedRealtimeNanos,
        )
    }

    /** Gives the hub the app context. Safe to call more than once. */
    fun attach(appContext: Context) {
        context = appContext.applicationContext ?: appContext
    }
}

/**
 * The exported service that hooked processes bind to with the action
 * `dev.nightjar.mast.HOOK_SINK`. Any app can bind, so every call checks the caller in [HookHub].
 * Calls on other actions get no binder.
 */
class HookSinkService : Service() {
    private val binder by lazy { HookSinkBinder(HookHost.hub) }

    override fun onCreate() {
        super.onCreate()
        HookHost.attach(this)
    }

    override fun onBind(intent: Intent?): IBinder? = if (intent?.action == SINK_ACTION) binder else null

    companion object {
        const val SINK_ACTION: String = "dev.nightjar.mast.HOOK_SINK"
    }
}

/**
 * IHookSink of the app. Passes the binder caller's UID to the hub with each call. No exception
 * leaves this class: register() answers rejected, and one-way calls end silently.
 */
internal class HookSinkBinder(private val hub: HookHub) : IHookSink.Stub() {
    /** Opens the session of the caller and returns its binder, or null when the app refuses it. */
    override fun register(control: IHookControl?, processName: String?, hookManifest: Array<out String?>?): IHookSession? =
        try {
            val callingUid = Binder.getCallingUid()
            val session = hub.open(callingUid, control?.let(::AndroidControlEndpoint), processName, hookManifest)
            if (session == HookHub.NO_SESSION) null else HookSessionBinder(hub, session)
        } catch (_: Exception) {
            null
        }
}

/**
 * The session of one hooked process. Each call carries the session of this binder and the UID of
 * the binder caller, so two processes of one UID stay apart, and a binder that was handed to
 * another UID gets nothing through. No exception leaves a call.
 */
internal class HookSessionBinder(private val hub: HookHub, private val session: Long) : IHookSession.Stub() {
    override fun onManifestChanged(hookManifest: Array<out String?>?) {
        guard { hub.onManifestChanged(session, Binder.getCallingUid(), hookManifest) }
    }

    override fun onEvent(channelSeq: Long, normalizedEvent: ByteArray?) {
        guard { hub.onEvent(session, Binder.getCallingUid(), channelSeq, normalizedEvent) }
    }

    override fun onEventsDropped(droppedTotal: Long) {
        guard { hub.onEventsDropped(session, Binder.getCallingUid(), droppedTotal) }
    }

    override fun onConfirmRequest(confirmId: Long, kind: Int, details: ByteArray?) {
        guard { hub.onConfirmRequest(session, Binder.getCallingUid(), confirmId, kind, details) }
    }

    override fun onCommandResult(requestId: Long, status: Int, result: ByteArray?) {
        guard { hub.onCommandResult(session, Binder.getCallingUid(), requestId, status, result) }
    }

    private inline fun guard(call: () -> Unit) {
        try {
            call()
        } catch (_: Exception) {
            // Nothing may reach the binder thread.
        }
    }
}

/** [ControlEndpoint] over the IHookControl binder proxy of one hooked process. */
internal class AndroidControlEndpoint(private val control: IHookControl) : ControlEndpoint {
    private val lock = Any()
    private var recipient: IBinder.DeathRecipient? = null

    override fun linkToDeath(onDeath: () -> Unit): Boolean {
        val link = IBinder.DeathRecipient {
            try {
                onDeath()
            } catch (_: Exception) {
                // The death callback runs on a binder thread.
            }
        }
        return try {
            control.asBinder().linkToDeath(link, 0)
            synchronized(lock) { recipient = link }
            true
        } catch (_: RemoteException) {
            false
        }
    }

    override fun unlinkToDeath() {
        val link = synchronized(lock) { recipient.also { recipient = null } } ?: return
        try {
            control.asBinder().unlinkToDeath(link, 0)
        } catch (_: RuntimeException) {
            // Already unlinked or dead.
        }
    }

    override fun sameAs(other: ControlEndpoint): Boolean =
        other is AndroidControlEndpoint && other.control.asBinder() == control.asBinder()

    override fun setKillSwitches(allOff: Boolean, offHookIds: List<String>): Boolean =
        attempt { control.setKillSwitches(allOff, offHookIds.toTypedArray()) }

    override fun setPolicySnapshot(snapshot: ByteArray): Boolean = attempt { control.setPolicySnapshot(snapshot) }

    override fun release(confirmId: Long, allow: Boolean): Boolean = attempt { control.release(confirmId, allow) }

    override fun runCommand(requestId: Long, kind: Int, payload: ByteArray): Boolean =
        attempt { control.runCommand(requestId, kind, payload) }

    private inline fun attempt(call: () -> Unit): Boolean = try {
        call()
        true
    } catch (_: RemoteException) {
        false
    } catch (_: RuntimeException) {
        false
    }
}

/** [PeerIdentity] from the app's PackageManager. A process that binds to the app is visible to it. */
internal class AndroidPeerIdentity(private val context: () -> Context?) : PeerIdentity {
    override fun packagesForUid(uid: Int): List<String>? = read { pm ->
        pm.getPackagesForUid(uid)?.toList()
    }

    override fun certDigests(packageName: String): Set<String>? = read { pm ->
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        pm.getPackageInfo(packageName, flags).signingInfo?.apkContentsSigners
            ?.map { ModuleApk.sha256Hex(it.toByteArray()) }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
    }

    override fun isSystemPackage(packageName: String): Boolean? = read { pm ->
        val info = pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        info.flags and ApplicationInfo.FLAG_SYSTEM != 0
    }

    private inline fun <T> read(query: (PackageManager) -> T?): T? = try {
        context()?.packageManager?.let(query)
    } catch (_: Exception) {
        null
    }
}
