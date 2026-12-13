package dev.nightjar.mast.app.wiring.radioactions

import android.content.Context
import android.telephony.TelephonyManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull

/**
 * Asks for one [TriggerCause.PHONE_READY] pass of a SIM when the system announces a carrier
 * configuration change for it.
 *
 * Android sends the change after it loads a SIM, and it loads the allowed network types of the SIM
 * from its subscription database at that load. Before the load the phone service drops a write of
 * those types. A modem restart reloads every SIM, and the SIM can register on a network before the
 * load, so the registration pass can come too early. This pass comes after the load: a change that
 * the phone did not take runs again then, with no timer.
 *
 * A slot that this phone does not have gives no pass.
 *
 * @param slots The slot index of each carrier configuration change.
 * @param slotCount The number of SIM slots that the phone has now.
 */
class CarrierConfigReadyTriggerSource(
    private val slots: Flow<Int>,
    private val slotCount: () -> Int,
) : ReconcileTriggerSource {
    override val name: String = "carrier_config"

    override fun triggers(): Flow<ReconcileTrigger> = slots.mapNotNull { slot ->
        val count = try {
            slotCount()
        } catch (_: RuntimeException) {
            // A count that cannot be read never drops the pass of a real slot.
            MAX_SLOTS
        }
        if (slot in 0 until count.coerceIn(0, MAX_SLOTS)) ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(slot)) else null
    }

    private companion object {
        /** The most slots that the root helper can address (slot index 0 to 7). */
        const val MAX_SLOTS: Int = 8
    }
}

/** Binds the carrier configuration change as a reconcile source. */
@Module
@InstallIn(SingletonComponent::class)
object CarrierConfigReadyTriggerModule {
    @Provides
    @IntoSet
    fun carrierConfigReadyTriggerSource(
        @ApplicationContext context: Context,
        changes: CarrierConfigChanges,
    ): ReconcileTriggerSource {
        val telephony = context.getSystemService(TelephonyManager::class.java)
        return CarrierConfigReadyTriggerSource(changes.slots) { telephony?.activeModemCount ?: MAX_SLOTS_FALLBACK }
    }

    /** The slot count when the phone gives no TelephonyManager: every slot that the root helper can address. */
    private const val MAX_SLOTS_FALLBACK: Int = 8
}
