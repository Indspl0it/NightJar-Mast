package dev.nightjar.mast.backend.aosp.inputs

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.telephony.ims.ImsException
import android.telephony.AccessNetworkConstants
import android.telephony.ims.ImsManager
import android.telephony.ims.ImsMmTelManager
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.ImsRegistrationAttributes
import android.telephony.ims.RegistrationManager
import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import dev.nightjar.mast.backend.aosp.nfw.HookFreeAccess
import dev.nightjar.mast.backend.aosp.nfw.hookFreeAvailability
import dev.nightjar.mast.backend.aosp.observe.AospStream
import dev.nightjar.mast.backend.aosp.observe.HookFreeStream
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Android reads of the framework inputs. Each input is one stream of the AOSP provider and
 * uses the shared framework sequence counter through [stamper].
 *
 * - Radio power: airplane mode from the global settings, read again after each airplane mode
 *   broadcast.
 * - Network name: the telephony collector already sends the network names in its cell events;
 *   this stream only probes that the framework reports a name.
 * - eSIM profiles: not here. The eSIM profile collector owns that capability (profile downloads
 *   and deletes with their class, from a root read), and the SIM-change collector sends switches.
 * - Call forwarding: the call forwarding indicator of each active SIM (unconditional forwarding
 *   only), so it is degraded.
 * - IMS registration: needs the precise phone state permission, which Android gives only to
 *   privileged apps. Without it the capability needs the LSPosed module.
 * - Throughput: the mobile byte counters, read at each mobile network event. They show the traffic
 *   used, not what the link can carry, so it is degraded.
 * - Package permissions: probes that the package manager shows the other installed apps.
 * - Wi-Fi calling key exchange (IKE with the ePDG): claimed unavailable. The IKE negotiation runs
 *   in the IWLAN service of the phone (on Qualcomm phones a vendor service, on others the IWLAN
 *   mainline module). Neither gives the Diffie-Hellman group or the ePDG DNS answers to an app
 *   through an API, a broadcast or a readable log, so no producer exists. The detector then shows
 *   its "this phone does not report the key exchange" text.
 *
 * Every receiver accepts only protected system broadcasts, so another app cannot send false data.
 */
internal class AndroidFrameworkInputs(
    context: Context,
    private val stamper: EventStamper,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val app: Context = context.applicationContext
    private val imsDelivered = AtomicBoolean(false)

    /** Every stream of the framework inputs. */
    fun streams(): List<AospStream> = listOf(
        stream("radio_power", FrameworkInputs.RADIO_POWER, { probeRadioPower() }, { radioPower() }),
        stream("netname", FrameworkInputs.NETWORK_NAME, { probeNetworkName() }, { probeOnly() }),
        stream("forwarding", FrameworkInputs.FORWARDING, { probeForwarding() }, { forwarding() }),
        stream("ims", FrameworkInputs.IMS_REGISTRATION, { probeIms() }, { ims() }),
        stream("throughput", FrameworkInputs.THROUGHPUT, { probeThroughput() }, { throughput() }),
        stream("packages", FrameworkInputs.PACKAGE_PERMISSIONS, { probePackages() }, { probeOnly() }),
        stream("ike", FrameworkInputs.IKE, { FrameworkInputs.probed(FrameworkInputs.IKE, AvailabilityStatus.UNAVAILABLE) }, { probeOnly() }),
    )

    private fun stream(
        name: String,
        capability: CapabilityId,
        probe: suspend () -> Availability,
        events: () -> Flow<NormalizedEvent>,
        dropped: () -> Long = { 0L },
    ): AospStream = HookFreeStream(name, capability, { mapOf(capability to probe()) }, { events() }, dropped)

    // ---- Probes ----

    private suspend fun probeRadioPower(): Availability = withContext(ioDispatcher) {
        airplaneMode()
        FrameworkInputs.probed(FrameworkInputs.RADIO_POWER, AvailabilityStatus.AVAILABLE)
    }

    private suspend fun probeNetworkName(): Availability = withContext(ioDispatcher) {
        val name = app.getSystemService(TelephonyManager::class.java)?.networkOperatorName.orEmpty()
        val status = if (name.isNotBlank()) AvailabilityStatus.AVAILABLE else AvailabilityStatus.UNVERIFIED
        FrameworkInputs.probed(FrameworkInputs.NETWORK_NAME, status)
    }

    private fun probeForwarding(): Availability = FrameworkInputs.probed(
        FrameworkInputs.FORWARDING,
        if (granted(Manifest.permission.READ_PHONE_STATE)) AvailabilityStatus.DEGRADED else AvailabilityStatus.NEEDS_PERMISSION,
    )

    private fun probeIms(): Availability = hookFreeAvailability(
        FrameworkInputs.IMS_REGISTRATION,
        when {
            !granted(PERMISSION_READ_PRECISE_PHONE_STATE) -> HookFreeAccess.NOT_EXPOSED
            imsDelivered.get() -> HookFreeAccess.EXPOSED
            else -> HookFreeAccess.UNKNOWN
        },
    )

    private suspend fun probeThroughput(): Availability = withContext(ioDispatcher) {
        val supported = TrafficStats.getMobileRxBytes() != TrafficStats.UNSUPPORTED.toLong()
        val status = if (supported) AvailabilityStatus.DEGRADED else AvailabilityStatus.UNAVAILABLE
        FrameworkInputs.probed(FrameworkInputs.THROUGHPUT, status)
    }

    private suspend fun probePackages(): Availability = withContext(ioDispatcher) {
        val visible = app.packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L)).size
        // Without package visibility an app sees only itself and a few system packages.
        val status = if (visible > MIN_VISIBLE_PACKAGES) AvailabilityStatus.AVAILABLE else AvailabilityStatus.DEGRADED
        FrameworkInputs.probed(FrameworkInputs.PACKAGE_PERMISSIONS, status)
    }

    // ---- Events ----

    /** A stream whose events other collectors send. It must not end, or the provider restarts it. */
    private fun probeOnly(): Flow<NormalizedEvent> = flow { awaitCancellation() }

    private fun radioPower(): Flow<NormalizedEvent> = callbackFlow {
        trySend(FrameworkInputs.radioPowerEvent(stamper, airplaneMode()))
        val receiver = receiver { _ -> trySend(FrameworkInputs.radioPowerEvent(stamper, airplaneMode())) }
        app.registerReceiver(receiver, IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED), Context.RECEIVER_EXPORTED)
        awaitClose { unregister(receiver) }
    }.distinctUntilChanged { a, b -> a.radio_power_changed == b.radio_power_changed }.flowOn(ioDispatcher)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun forwarding(): Flow<NormalizedEvent> = activeSubscriptions().flatMapLatest { subs ->
        merge(*subs.map { (subId, slot) -> forwardingOf(subId, slot) }.toTypedArray())
    }

    private fun forwardingOf(subId: Int, slot: Int): Flow<NormalizedEvent> = callbackFlow {
        val manager = app.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subId)
        if (manager == null) {
            close()
            return@callbackFlow
        }
        val callback = object : TelephonyCallback(), TelephonyCallback.CallForwardingIndicatorListener {
            override fun onCallForwardingIndicatorChanged(active: Boolean) {
                // A change while the screen is on and the phone is in use is most likely the user's own.
                val inUse = app.getSystemService(PowerManager::class.java)?.isInteractive == true
                trySend(FrameworkInputs.forwardingEvent(stamper, slot, active, userInitiated = inUse))
            }
        }
        manager.registerTelephonyCallback(DIRECT, callback)
        awaitClose { manager.unregisterTelephonyCallback(callback) }
    }.distinctUntilChanged { a, b -> a.forwarding_state?.active == b.forwarding_state?.active }

    /**
     * The IMS registration callback of each active SIM. It needs the precise phone state
     * permission, which only a privileged app has (the boot module gives it). Without the
     * permission the stream only reports that the input needs the hook module, which sends the same
     * events on the bus. A SIM change moves the callbacks: the old ones end, the new ones start.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun ims(): Flow<NormalizedEvent> {
        if (!granted(PERMISSION_READ_PRECISE_PHONE_STATE)) {
            // The cause of a silent IMS input on a phone where the boot module is not installed
            // (the module makes the app a privileged app, which is the only way to hold the
            // permission). The line is the evidence for the limit that the capability shows.
            NjLog.i(TAG, "The IMS registration gives no events: the precise phone state permission is not granted.")
            return probeOnly()
        }
        return activeSubscriptions().flatMapLatest { subs ->
            NjLog.i(TAG, "The IMS registration callbacks start for ${subs.size} active SIMs.")
            merge(*subs.map { (subId, slot) -> imsOf(subId, slot) }.toTypedArray())
        }
    }

    /**
     * One event for each report of the IMS registration of [slot]. A report of "not registered" is
     * sent again each time, because a refused registration shows as a new report of the same state.
     * A SIM that cannot register the callback gives no event.
     */
    internal fun imsOf(subId: Int, slot: Int): Flow<NormalizedEvent> = callbackFlow {
        // The check sits in this method so that lint and a reader see it next to the registration.
        // The permission can go after the stream starts. Then the input is not available, and the
        // stream waits for the next start. It does not end, so nothing restarts it.
        if (app.checkSelfPermission(PERMISSION_READ_PRECISE_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The IMS registration is not available: the precise phone state permission is not granted.")
            awaitClose { }
            return@callbackFlow
        }
        val manager = try {
            app.getSystemService(ImsManager::class.java)?.getImsMmTelManager(subId)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (manager == null) {
            NjLog.w(TAG, "The IMS registration is not available: a SIM has no IMS manager.")
            close()
            return@callbackFlow
        }
        val callback = object : RegistrationManager.RegistrationCallback() {
            override fun onRegistered(attributes: ImsRegistrationAttributes) {
                imsDelivered.set(true)
                trySend(FrameworkInputs.imsEvent(stamper, slot, true, techOf(attributes)))
            }

            override fun onUnregistered(info: ImsReasonInfo) {
                imsDelivered.set(true)
                trySend(FrameworkInputs.imsEvent(stamper, slot, false, FrameworkInputs.IMS_TECH_NONE))
            }
        }
        when (registerIms(manager, callback)) {
            ImsRegistration.REFUSED -> {
                close()
                return@callbackFlow
            }
            ImsRegistration.NO_PERMISSION -> {
                awaitClose { }
                return@callbackFlow
            }
            ImsRegistration.DONE -> Unit
        }
        awaitClose { unregisterIms(manager, callback) }
    }

    private enum class ImsRegistration { DONE, REFUSED, NO_PERMISSION }

    // The platform calls sit in their own methods, outside any lambda: the lint check of a missing
    // permission sees a handler for the refusal only there.
    private fun registerIms(manager: ImsMmTelManager, callback: RegistrationManager.RegistrationCallback): ImsRegistration =
        if (app.checkSelfPermission(PERMISSION_READ_PRECISE_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The IMS registration is not available: the precise phone state permission is not granted.")
            ImsRegistration.NO_PERMISSION
        } else {
            try {
                manager.registerImsRegistrationCallback(DIRECT, callback)
                ImsRegistration.DONE
            } catch (e: ImsException) {
                NjLog.w(TAG, "The IMS registration is not available: the callback was refused.", e)
                ImsRegistration.REFUSED
            } catch (e: SecurityException) {
                NjLog.w(TAG, "The IMS registration is not available: the system refused the permission.", e)
                ImsRegistration.NO_PERMISSION
            }
        }

    private fun unregisterIms(manager: ImsMmTelManager, callback: RegistrationManager.RegistrationCallback) {
        if (app.checkSelfPermission(PERMISSION_READ_PRECISE_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The IMS registration callback was not removed: the permission is gone.")
            return
        }
        try {
            manager.unregisterImsRegistrationCallback(callback)
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The IMS registration callback was not removed: the permission is gone.", e)
        } catch (e: RuntimeException) {
            // The phone service is gone. Nothing is left to remove.
            NjLog.w(TAG, "The IMS registration callback was not removed: the phone service is gone.", e)
        }
    }

    /**
     * The access technology of a registration, as far as the public API tells it: Wi-Fi calling
     * shows as IWLAN. The radio technology of a mobile registration is a system API, so it stays
     * unspecified.
     */
    private fun techOf(attributes: ImsRegistrationAttributes): Int =
        if (attributes.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WLAN) {
            FrameworkInputs.IMS_TECH_IWLAN
        } else {
            IMS_TECH_MOBILE_UNKNOWN
        }

    /**
     * One event per window with traffic. The counters have no change notice, so a window ends at a
     * mobile network event: the network connects, loses its link, or the network reports new
     * capabilities or link properties. Events less than [THROUGHPUT_MIN_WINDOW_MS] apart do not
     * end a window, so a burst of network events gives one longer window. There is no timer.
     */
    private fun throughput(): Flow<NormalizedEvent> = callbackFlow {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            awaitClose { }
            return@callbackFlow
        }
        val meter = FrameworkInputs.ThroughputMeter()
        val lock = Any()
        var lastNs = Long.MIN_VALUE
        fun sampleNow(force: Boolean) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val window = synchronized(lock) {
                if (!force && lastNs != Long.MIN_VALUE &&
                    nowNs - lastNs < THROUGHPUT_MIN_WINDOW_MS * NANOS_PER_MILLI
                ) {
                    return
                }
                lastNs = nowNs
                meter.sample(TrafficStats.getMobileRxBytes(), TrafficStats.getMobileTxBytes(), nowNs)
            }
            if (window != null) {
                val slot = SubscriptionManager.getSlotIndex(SubscriptionManager.getDefaultDataSubscriptionId())
                trySend(stamper.envelope(slot).copy(throughput_observed = window))
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = sampleNow(force = true)

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                sampleNow(force = false)

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                sampleNow(force = false)

            override fun onLost(network: Network) = sampleNow(force = true)
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()
        try {
            manager.registerNetworkCallback(request, callback)
        } catch (e: SecurityException) {
            close()
            return@callbackFlow
        }
        // The first sample sets the start of the first window.
        sampleNow(force = true)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.flowOn(ioDispatcher)

    // ---- Support ----

    /** The active subscriptions as (subscription id, slot), again after each change. */
    private fun activeSubscriptions(): Flow<List<Pair<Int, Int>>> {
        if (!granted(Manifest.permission.READ_PHONE_STATE)) return emptyFlowThatWaits()
        return callbackFlow {
            val manager = app.getSystemService(SubscriptionManager::class.java)
            if (manager == null) {
                awaitClose { }
                return@callbackFlow
            }
            fun read(): List<Pair<Int, Int>> = try {
                manager.activeSubscriptionInfoList.orEmpty()
                    .filter { it.simSlotIndex >= 0 }
                    .map { it.subscriptionId to it.simSlotIndex }
                    .sortedBy { it.second }
            } catch (e: SecurityException) {
                emptyList()
            }
            val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                override fun onSubscriptionsChanged() {
                    trySend(read())
                }
            }
            trySend(read())
            manager.addOnSubscriptionsChangedListener(DIRECT, listener)
            awaitClose { manager.removeOnSubscriptionsChangedListener(listener) }
        }.distinctUntilChanged().flowOn(ioDispatcher)
    }

    private fun emptyFlowThatWaits(): Flow<List<Pair<Int, Int>>> = flow { awaitCancellation() }

    private fun airplaneMode(): Boolean =
        Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    private fun granted(permission: String): Boolean =
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun receiver(onIntent: (Intent) -> Unit): BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context, intent: Intent) {
            onIntent(intent)
        }
    }

    private fun unregister(receiver: BroadcastReceiver) {
        try {
            app.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            // The receiver was not registered any more. Nothing to release.
        }
    }

    private companion object {
        const val TAG: String = "AndroidFrameworkInputs"

        /** A mobile registration whose radio technology the public API does not give. */
        const val IMS_TECH_MOBILE_UNKNOWN: Int = -2

        const val PERMISSION_READ_PRECISE_PHONE_STATE: String = "android.permission.READ_PRECISE_PHONE_STATE"

        /** The shortest window of one throughput event. */
        const val THROUGHPUT_MIN_WINDOW_MS: Long = 1_000L
        const val NANOS_PER_MILLI: Long = 1_000_000L
        const val MIN_VISIBLE_PACKAGES: Int = 50
        val DIRECT: Executor = Executor { it.run() }
    }
}
