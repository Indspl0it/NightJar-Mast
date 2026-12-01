package dev.nightjar.mast.app.wiring.enforcement2

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeConnectTriggers
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.EnforcementControl
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.enforcement.restore.EnforcementPause
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.watchdog.BridgeLink
import dev.nightjar.mast.enforcement.watchdog.BridgeLinkCheck
import dev.nightjar.mast.enforcement.watchdog.BridgeWatchdog
import dev.nightjar.mast.policy.reconcile.diff.DesiredEncoder
import kotlinx.coroutines.CoroutineScope
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wires the bridge watchdog, restore everything and the enforcement control into the app.
 *
 * - [BridgeLink] comes from the bridge client: connected when its health is up, alive on each
 *   batch and while up, lost when it leaves up. A restart request checks root again and starts the
 *   client connection.
 * - The watchdog starts once on the app-start scope, right after the journal start-up resolution.
 *   Restore everything needs no watch: it never defers a revert.
 * - The enforcement pause is not bound: the policy has no paused state yet. Restore everything then
 *   still reverts every change, but never reports the run as complete. The watch start logs it.
 */
@Module
@InstallIn(SingletonComponent::class)
object EnforcementControlWiringModule {

    /** The app-start position: just after the journal start-up resolution. */
    const val ENFORCEMENT_WATCH_ORDER: Int = 160

    @Provides
    @Singleton
    fun bridgeLink(
        @ApplicationContext context: Context,
        client: BridgeClient,
        monitor: BridgeHealthMonitor,
    ): BridgeLink = ClientBridgeLink(
        health = client.health,
        activity = client.stats,
        restart = {
            val availability = monitor.recheckRoot()
            val canStart = availability.rootCheck == RootCheck.GRANTED &&
                availability.state != BridgeAvailabilityState.STOPPED
            if (canStart) client.start()
        },
        restartTriggers = BridgeConnectTriggers.of(context),
    )

    @Provides
    @Singleton
    fun enforcementControl(
        restore: RestoreEverything,
        watchdog: BridgeWatchdog,
        actions: Provider<Set<@JvmSuppressWildcards ActionPlugin>>,
        reconciler: Optional<ReconcilerApi>,
        encoder: Provider<DesiredEncoder>,
    ): EnforcementControl = AppEnforcementControl(
        restore = { restore.restoreEverything() },
        frozen = { watchdog.frozen },
        runsWithoutBridge = { actions.get().any { !BridgeLinkCheck.needsBridge(it.meta.requires) } },
        reconciler = reconciler.orElse(null),
        preview = {
            restore.preview()?.map { RestorePreviewWords.decorate(it, actions.get(), encoder.get()) }
        },
    )

    @Provides
    @Singleton
    fun enforcementWatchStart(
        watchdog: Provider<BridgeWatchdog>,
        pause: Optional<EnforcementPause>,
    ): EnforcementWatchStart = EnforcementWatchStart(
        startWatchdog = { scope -> watchdog.get().start(scope) },
        pauseBound = pause.isPresent,
        warn = { message -> NjLog.w(TAG, message) },
    )

    private const val TAG = "NightJarEnforcement"

    @Provides
    @IntoSet
    fun enforcementWatchTask(
        starter: Provider<EnforcementWatchStart>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "enforcement_watch"
        override val order: Int = ENFORCEMENT_WATCH_ORDER

        // The watchdog is built here, not when the task set is built.
        override fun start() {
            starter.get().start(scope)
        }
    }
}

/**
 * Starts the bridge watchdog, once per process. Restore everything has no watch to start: it never
 * defers a revert, so nothing waits.
 *
 * When no enforcement pause is bound it logs that once: restore everything then reverts every
 * change but a reconcile run can apply them again, and the run is never reported as complete.
 */
class EnforcementWatchStart internal constructor(
    private val startWatchdog: (CoroutineScope) -> Unit,
    private val pauseBound: Boolean = true,
    private val warn: (String) -> Unit = {},
) {
    private val started = AtomicBoolean(false)

    /** Starts the watchdog in [scope]. A second call does nothing and returns false. */
    fun start(scope: CoroutineScope): Boolean {
        if (!started.compareAndSet(false, true)) return false
        if (!pauseBound) warn(PAUSE_UNBOUND)
        startWatchdog(scope)
        return true
    }

    internal companion object {
        const val PAUSE_UNBOUND: String =
            "No enforcement pause is bound: the policy has no paused state. Restore everything " +
                "reverts every change, but it is never complete and a later run can apply the changes again."
    }
}
