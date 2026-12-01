package dev.nightjar.mast.backend.aosp.telephony

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Framework access for the cell, signal, service state and network type collector. Tests use a fake. */
internal interface TelephonySource {
    /** What the app may read now. Fast: it only checks permissions and services. */
    fun access(): TelephonyAccess

    /**
     * One element each time the active subscriptions may have changed. Elements carry no data:
     * the collector calls [readSubscriptions] after each one. The flow registers its listener when
     * it is collected and removes it when the collection ends. When the listener cannot register,
     * the flow ends at once.
     */
    fun subscriptionChanges(): Flow<Unit>

    /** Reads the active subscriptions now. It blocks, so call it on a background dispatcher. */
    fun readSubscriptions(): SubscriptionsRead

    /**
     * The framework callbacks of subscription [subscriptionId], in the order the framework
     * delivered them. The collection registers one callback per [TelephonyListener] and sends
     * [TelephonyUpdate.Listeners] once with the listeners that failed. The cancellation of the
     * collection unregisters every callback. The buffer is bounded: a callback that finds it full
     * is dropped and counted in [dropped].
     */
    fun updates(subscriptionId: Int): Flow<TelephonyUpdate>

    /**
     * Reads the allowed network types of subscription [subscriptionId]: one bit mask per reason
     * (user, carrier, 2G switch). Null when the app may not read them or the read failed. It
     * blocks, so call it on a background dispatcher.
     *
     * The framework requires the privileged phone-state permission (READ_PRIVILEGED_PHONE_STATE)
     * for this read, which only a privileged install has. Without it the result is always null, so
     * a network type change is never attributed to an allowed network types change seen here;
     * only the changes that NightJar records itself are attributed.
     */
    fun readAllowedNetworkTypes(subscriptionId: Int): Map<Int, Long>?

    /**
     * Asks the modem for the current cells of subscription [subscriptionId]
     * (`TelephonyManager.requestCellInfoUpdate`) and returns them. The cell listener alone is not
     * enough: many modems report cells only when asked, and the framework drops a cell listener
     * that registered while the app could not read the location.
     *
     * Null when the app may not read the cells, when the request failed or when no answer came in
     * time. An empty list when the modem reports no cell, which is also what the framework answers
     * to a background app without background location access. Never throws.
     */
    suspend fun requestCells(subscriptionId: Int): List<RawCell>?

    /**
     * One element each time a permission or app-op that decides the cell access of the app changes.
     * Never throws.
     */
    fun accessChanges(): Flow<Unit> = emptyFlow()

    /** The number of callbacks dropped because the buffer was full, since the source was made. */
    val dropped: Long
}
