package dev.nightjar.mast.app.wiring.policy3

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.alerts.R as AlertsR
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.alerts.system.SelfAlertGate
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.app.wiring.towers.UntrustedTowerMarks
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.restore.RestoreStatus
import dev.nightjar.mast.enforcement.runtime.RadioMechanisms
import dev.nightjar.mast.policy.reconcile.servicelost.RadioChangeReverter
import dev.nightjar.mast.policy.reconcile.servicelost.ServiceLostNotices
import dev.nightjar.mast.policy.reconcile.servicelost.ServiceLostWatcher
import dev.nightjar.mast.policy.triggers.untrusted.UntrustedTowerTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the service lost notice: a SIM that loses service right after a NightJar radio change gets
 * one quiet notice with the action "Put it back". NightJar repairs nothing by itself. The watch
 * starts with the app and runs only on events. The put-back runs on the tap of the user. It first
 * turns the features off in the settings of the user, then reverts them, so the reconciler does
 * not apply them again in between. A put-back that fails is reported and the notice stays. The watch
 * skips a cell avoid change only while the automatic tower block is the trigger in use for that SIM.
 */
@Module
@InstallIn(SingletonComponent::class)
object ServiceLostWiringModule {
    private const val FEATURE_OFF = "off"

    @Provides
    @Singleton
    fun radioChangeReverter(
        restore: Provider<RestoreEverything>,
        policy: Provider<PolicyEngineApi>,
    ): RadioChangeReverter = RadioChangeReverter { sim ->
        val restoreAll = restore.get()
        val features = restoreAll.openFeatures(sim, RadioMechanisms.ALL) ?: return@RadioChangeReverter false
        // The user's choice is the wanted state: the features go off in the user's settings first,
        // so a reconcile pass between the two steps cannot apply them again.
        val overridden = features.all { feature ->
            try {
                policy.get().setOverride(sim, feature, FEATURE_OFF)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                false
            }
        }
        val items = restoreAll.restoreSim(sim, RadioMechanisms.ALL)
        overridden && items.all { it.status == RestoreStatus.REVERTED || it.status == RestoreStatus.ALREADY_PREVIOUS }
    }

    @Provides
    @Singleton
    fun serviceLostNotices(
        @ApplicationContext context: Context,
        sink: Provider<NoticeSink>,
        gate: SelfAlertGate,
    ): ServiceLostNotices = ServiceLostNotifier(context, sink.get(), AlertsR.drawable.nj_alert_small_icon, gate)

    @Provides
    @Singleton
    fun serviceLostWatcher(
        bus: EventBus,
        notices: ServiceLostNotices,
        marks: Provider<UntrustedTowerMarks>,
    ): ServiceLostWatcher = ServiceLostWatcher(
        bus = bus,
        notices = notices,
        ignoresChange = { featureId, sim -> isAppBlockChange(marks.get(), featureId, sim) },
    )

    /**
     * True when the change of [featureId] on [sim] comes from the automatic tower block of the app.
     * That block lifts itself and tells the user itself, so the cell avoid is not the cause of a
     * loss. The mark of the user wins over the app block, so a change counts as the app block only
     * while the trigger in use for that SIM is the app block. A loss that the own mark of the user
     * caused still gets its notice.
     */
    internal fun isAppBlockChange(marks: ReactiveTriggerSource, featureId: String, sim: Int): Boolean {
        if (featureId != UntrustedTowerTrigger.FEATURE) return false
        val trigger = marks.active(featureId, SimSlot(sim)) ?: return false
        return trigger.id.startsWith(UntrustedTowerMarks.APP_BLOCK_ID_PREFIX)
    }

    @Provides
    @IntoSet
    fun serviceLostStart(
        watcher: Provider<ServiceLostWatcher>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "service_lost_notice"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            watcher.get().start(scope)
        }
    }
}
