package dev.nightjar.mast.app.wiring.callcontext

import android.os.SystemClock
import android.telephony.SubscriptionManager
import dev.nightjar.mast.core.api.event.EventBus
import kotlinx.coroutines.CoroutineScope

/** Builds the framework call source of the call context that also publishes the calls on the bus. */
object CallEventPublishing {
    /**
     * [framework] with publishing on [bus]. The SIM slot of a subscription comes from the
     * framework; a subscription without a slot gives a device-wide event.
     */
    fun source(
        framework: CallStateSource,
        bus: EventBus,
        scope: CoroutineScope,
        emergencyFlag: EmergencyCallFlag,
    ): CallStateSource =
        PublishingCallStateSource(
            inner = framework,
            bus = bus,
            scope = scope,
            emergencyFlag = emergencyFlag,
            slotOf = { subscriptionId -> SubscriptionManager.getSlotIndex(subscriptionId) },
            elapsedNs = SystemClock::elapsedRealtimeNanos,
            wallMs = System::currentTimeMillis,
        )
}
