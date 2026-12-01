package dev.nightjar.mast.app.wiring.radioactions

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.CarrierConfigManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The carrier configuration changes that the system announces
 * (`CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED`), as the slot index of each change. A
 * change that names no slot is sent for every slot that the phone can have.
 *
 * It is a hot flow, fed by one receiver that stays for the life of the process, so a reader that
 * starts to listen before it sends a carrier override never misses the change that follows. It
 * replaces a loop that reads the value again and again.
 */
@Singleton
class CarrierConfigChanges @Inject constructor(@ApplicationContext context: Context) {
    private val changes = MutableSharedFlow<Int>(extraBufferCapacity = BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The slot index of each carrier configuration change. */
    val slots: SharedFlow<Int> = changes.asSharedFlow()

    init {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED) return
                val slot = intent.getIntExtra(SLOT_EXTRA, NO_SLOT)
                if (slot == NO_SLOT) {
                    for (each in 0..RootBinderRequest.MAX_SLOT) changes.tryEmit(each)
                } else {
                    changes.tryEmit(slot)
                }
            }
        }
        // The system sends the broadcast; the app does not need to export the receiver.
        context.registerReceiver(
            receiver,
            IntentFilter(CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED),
            Context.RECEIVER_NOT_EXPORTED,
        )
    }

    private companion object {
        /** `CarrierConfigManager` extra with the slot index (`android.telephony.extra.SLOT_INDEX`). */
        const val SLOT_EXTRA: String = "android.telephony.extra.SLOT_INDEX"
        const val NO_SLOT: Int = -1
        const val BUFFER: Int = 16
    }
}
