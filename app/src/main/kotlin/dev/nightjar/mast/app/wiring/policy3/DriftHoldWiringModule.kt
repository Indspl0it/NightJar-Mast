package dev.nightjar.mast.app.wiring.policy3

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
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.diff.DriftLedger
import dev.nightjar.mast.ui.protect.shield.HeldFeature
import dev.nightjar.mast.ui.protect.shield.ShieldDriftHolds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import javax.inject.Provider
import javax.inject.Singleton

/** The drift holds on the ledger: the user resume and the one-time release after the hook policy fix. */
class LedgerDriftHolds(
    private val ledger: DriftLedger,
    private val reconciler: Provider<ReconcilerApi>,
) : ShieldDriftHolds {
    override val held: Flow<Set<HeldFeature>> = ledger.holds.map { keys ->
        keys.mapTo(HashSet()) { HeldFeature(it.featureId, it.sim) }
    }

    override suspend fun resume(featureId: String) {
        if (releaseAll(ledger, setOf(featureId)) > 0) reconciler.get().requestRun(ReconcileReason.POLICY_CHANGED)
    }

    override suspend fun release(featureId: String, sim: SimSlot?): Int {
        if (sim == null) return releaseAll(ledger, setOf(featureId))
        ledger.load()
        var released = 0
        val keys = ledger.holds.value.filter { it.featureId == featureId && (it.sim == sim || it.sim == SimSlot.DEVICE) }
        for (key in keys) {
            if (ledger.release(key.featureId, key.sim)) released++
        }
        return released
    }

    companion object {
        /** Releases every hold of [featureIds] on every SIM and the whole phone. Returns how many. */
        suspend fun releaseAll(ledger: DriftLedger, featureIds: Set<String>): Int {
            ledger.load()
            var released = 0
            for (key in ledger.holds.value.filter { it.featureId in featureIds }) {
                if (ledger.release(key.featureId, key.sim)) released++
            }
            return released
        }
    }
}

/**
 * Binds the drift holds of the shield sheet, and runs one migration at start: the hook policy
 * features were paused for drift before the app kept the accepted hook policy across restarts.
 * Those holds came from a read-back fault, not from the phone, so they are released once. A marker
 * file in the no-backup folder makes sure that it runs only once.
 */
@Module
@InstallIn(SingletonComponent::class)
object DriftHoldWiringModule {
    private const val TAG = "NjDriftHoldMigration"

    /** The marker of the one-time release. */
    private const val MARKER = "drift-hold-hook-policy-released"

    /** The features on the hook policy table. */
    val HOOK_POLICY_FEATURES: Set<String> = setOf("esim_change_confirm")

    @Provides
    @Singleton
    fun shieldDriftHolds(ledger: DriftLedger, reconciler: Provider<ReconcilerApi>): ShieldDriftHolds =
        LedgerDriftHolds(ledger, reconciler)

    @Provides
    @IntoSet
    fun hookPolicyHoldMigration(
        @ApplicationContext context: Context,
        ledger: Provider<DriftLedger>,
        reconciler: Provider<ReconcilerApi>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "drift_hold_migration"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val marker = File(context.noBackupFilesDir, MARKER)
            if (marker.exists()) return
            scope.launch {
                val released = LedgerDriftHolds.releaseAll(ledger.get(), HOOK_POLICY_FEATURES)
                try {
                    marker.parentFile?.mkdirs()
                    marker.createNewFile()
                } catch (e: IOException) {
                    NjLog.w(TAG, "The migration marker cannot be written (${e::class.java.simpleName}).")
                }
                NjLog.i(TAG, "Released $released drift holds of the hook policy features.")
                if (released > 0) reconciler.get().requestRun(ReconcileReason.POLICY_CHANGED)
            }
        }
    }
}
