package dev.nightjar.mast.backend.aosp.telephony

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.AccessNetworkConstants
import android.telephony.CellIdentity
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellSignalStrength
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.CellSignalStrengthWcdma
import android.telephony.NetworkRegistrationInfo
import android.telephony.PhysicalChannelConfig
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * [TelephonySource] on the public telephony framework, without hooks.
 *
 * Each subscription gets its own `TelephonyManager` (`createForSubscriptionId`) and one
 * `TelephonyCallback` per listener, so that a missing permission stops only the listeners that
 * need it:
 * - cell info needs fine location and the phone-state permission; from the background it also
 *   needs background location, else the framework drops the listener without an error,
 * - display info needs the phone-state permission,
 * - physical channel configuration needs the precise phone-state permission, which only
 *   privileged apps get,
 * - signal strengths and service state need no runtime permission.
 *
 * The framework calls each listener once at registration with the current value, so no first
 * read is needed. The callbacks run on the binder thread and only copy values into the buffer,
 * which never blocks.
 */
internal class AndroidTelephonySource(private val context: Context) : TelephonySource {

    private val telephony: TelephonyManager? = context.getSystemService(TelephonyManager::class.java)
    private val subscriptions: SubscriptionManager? = context.getSystemService(SubscriptionManager::class.java)
    private val drops = AtomicLong(0)

    override val dropped: Long
        get() = drops.get()

    override fun access(): TelephonyAccess = TelephonyAccess(
        telephony = telephony != null && subscriptions != null &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS),
        phoneState = granted(Manifest.permission.READ_PHONE_STATE),
        fineLocation = granted(Manifest.permission.ACCESS_FINE_LOCATION),
        backgroundLocation = granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
        precisePhoneState = granted(PERMISSION_READ_PRECISE_PHONE_STATE),
        nonTerrestrialFlag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM,
    )

    override fun subscriptionChanges(): Flow<Unit> = callbackFlow {
        val manager = subscriptions
        val listener = subscriptionsChangedListener { trySend(Unit) }
        val listening = try {
            if (manager != null && listener != null) {
                manager.addOnSubscriptionsChangedListener(DIRECT, listener)
                true
            } else {
                false
            }
        } catch (e: SecurityException) {
            false
        } catch (e: IllegalStateException) {
            false
        }
        if (!listening) close()
        awaitClose {
            if (listening) {
                try {
                    if (listener != null) manager?.removeOnSubscriptionsChangedListener(listener)
                } catch (e: RuntimeException) {
                    // The telephony process is gone. Nothing to release.
                }
            }
        }
    }.conflate()

    override fun readSubscriptions(): SubscriptionsRead {
        val manager = subscriptions ?: return SubscriptionsRead.Failed
        if (!granted(Manifest.permission.READ_PHONE_STATE)) return SubscriptionsRead.PermissionDenied
        return try {
            SubscriptionsRead.Active(
                manager.activeSubscriptionInfoList.orEmpty().map { info ->
                    ActiveSubscription(subscriptionId = info.subscriptionId, slot = info.simSlotIndex)
                },
            )
        } catch (e: SecurityException) {
            SubscriptionsRead.PermissionDenied
        } catch (e: IllegalStateException) {
            SubscriptionsRead.Failed
        }
    }

    override fun updates(subscriptionId: Int): Flow<TelephonyUpdate> = callbackFlow {
        val manager = try {
            telephony?.createForSubscriptionId(subscriptionId)
        } catch (e: RuntimeException) {
            null
        }
        if (manager == null) {
            deliver(TelephonyUpdate.Listeners(TelephonyListener.entries.toSet()))
            awaitClose { }
            return@callbackFlow
        }
        val callbacks = callbacksFor(this)
        val registered = ArrayList<TelephonyCallback>(callbacks.size)
        val failed = HashSet<TelephonyListener>()
        for ((listener, callback) in callbacks) {
            try {
                manager.registerTelephonyCallback(DIRECT, callback)
                registered += callback
            } catch (e: SecurityException) {
                failed += listener
            } catch (e: IllegalStateException) {
                failed += listener
            }
        }
        deliver(TelephonyUpdate.Listeners(failed))
        awaitClose {
            for (callback in registered) {
                try {
                    manager.unregisterTelephonyCallback(callback)
                } catch (e: RuntimeException) {
                    // The telephony process is gone. Nothing to release.
                }
            }
        }
    }.buffer(BUFFER_CAPACITY)

    private val privilegedDeniedLogged = AtomicBoolean(false)

    // The call needs a privileged permission. A phone without it answers with a SecurityException.
    override fun readAllowedNetworkTypes(subscriptionId: Int): Map<Int, Long>? {
        val manager = try {
            telephony?.createForSubscriptionId(subscriptionId)
        } catch (e: RuntimeException) {
            null
        } ?: return null
        if (context.checkSelfPermission(PERMISSION_READ_PRIVILEGED_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            // The state does not change while the process lives, so one line is enough.
            if (privilegedDeniedLogged.compareAndSet(false, true)) {
                NjLog.w(TAG, "The allowed network types are not read: the privileged phone state permission is not granted.")
            }
            return null
        }
        val types = LinkedHashMap<Int, Long>()
        return try {
            for (reason in ALLOWED_TYPE_REASONS) types[reason] = manager.getAllowedNetworkTypesForReason(reason)
            types
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The allowed network types are not read: the system refused the permission.", e)
            null
        } catch (e: IllegalStateException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    override fun accessChanges(): Flow<Unit> = callbackFlow {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val listener = AppOpsManager.OnOpChangedListener { _, _ -> trySend(Unit) }
        val watching = try {
            ops?.startWatchingMode(AppOpsManager.OPSTR_FINE_LOCATION, context.packageName, listener)
            ops != null
        } catch (e: RuntimeException) {
            false
        }
        awaitClose { if (watching) ops?.stopWatchingMode(listener) }
    }.conflate()

    /** Sends the cell request. False when the system refused it or the telephony process is gone. */
    private fun sendCellRequest(manager: TelephonyManager, callback: TelephonyManager.CellInfoCallback): Boolean {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The cell request was refused: the location permission is gone.")
            return false
        }
        return try {
            manager.requestCellInfoUpdate(DIRECT, callback)
            true
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The cell request was refused: the system refused the location permission.", e)
            false
        } catch (e: RuntimeException) {
            // The telephony process is gone.
            false
        }
    }

    override suspend fun requestCells(subscriptionId: Int): List<RawCell>? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The cell request is not sent: the location permission is not granted.")
            return null
        }
        val manager = try {
            telephony?.createForSubscriptionId(subscriptionId)
        } catch (e: RuntimeException) {
            null
        } ?: return null
        return withTimeoutOrNull(CELL_REQUEST_TIMEOUT_MS) {
            suspendCancellableCoroutine<List<RawCell>?> { continuation ->
                // The framework answers once. The flag also guards against a late second answer.
                val answered = AtomicBoolean(false)
                fun answer(cells: List<RawCell>?) {
                    if (answered.compareAndSet(false, true) && continuation.isActive) continuation.resume(cells)
                }
                val callback = object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                        answer(cellInfo.asSequence().take(SimTelephonyTracker.MAX_CELLS).mapNotNull(::rawCell).toList())
                    }

                    override fun onError(errorCode: Int, detail: Throwable?) {
                        answer(null)
                    }
                }
                if (!sendCellRequest(manager, callback)) answer(null)
            }
        }
    }

    /** One callback per listener. Each sends its converted value into [scope]. */
    private fun callbacksFor(
        scope: ProducerScope<TelephonyUpdate>,
    ): List<Pair<TelephonyListener, TelephonyCallback>> = listOf(
        TelephonyListener.CELL_INFO to object : TelephonyCallback(), TelephonyCallback.CellInfoListener {
            override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>) {
                val cells = cellInfo.asSequence().take(SimTelephonyTracker.MAX_CELLS).mapNotNull(::rawCell).toList()
                scope.deliver(TelephonyUpdate.Cells(cells))
            }
        },
        TelephonyListener.SIGNAL_STRENGTHS to object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener {
            override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                val signals = guarded { signalStrength.cellSignalStrengths }.orEmpty().mapNotNull(::rawSignal)
                scope.deliver(TelephonyUpdate.Signals(signals))
            }
        },
        TelephonyListener.SERVICE_STATE to object : TelephonyCallback(), TelephonyCallback.ServiceStateListener {
            override fun onServiceStateChanged(serviceState: ServiceState) {
                rawServiceState(context, serviceState)?.let { scope.deliver(TelephonyUpdate.Service(it)) }
            }
        },
        TelephonyListener.DISPLAY_INFO to object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
            override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                val display = TelephonyUpdate.Display(
                    networkType = telephonyDisplayInfo.networkType,
                    overrideNetworkType = telephonyDisplayInfo.overrideNetworkType,
                )
                scope.deliver(display)
            }
        },
        TelephonyListener.PHYSICAL_CHANNELS to object :
            TelephonyCallback(),
            TelephonyCallback.PhysicalChannelConfigListener {
            override fun onPhysicalChannelConfigChanged(configs: MutableList<PhysicalChannelConfig>) {
                val channels = configs.asSequence()
                    .take(SimTelephonyTracker.MAX_CELLS)
                    .mapNotNull(::rawChannel)
                    .toList()
                scope.deliver(TelephonyUpdate.Channels(channels))
            }
        },
    )

    /** Sends [update] without waiting. A full buffer drops it and counts the drop. */
    private fun ProducerScope<TelephonyUpdate>.deliver(update: TelephonyUpdate) {
        val result = trySend(update)
        if (result.isFailure && !result.isClosed) drops.incrementAndGet()
    }

    private fun granted(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        /** The callbacks only copy values and call `trySend`, which never blocks. */
        val DIRECT: Executor = Executor { it.run() }

        const val PERMISSION_READ_PRECISE_PHONE_STATE: String = "android.permission.READ_PRECISE_PHONE_STATE"
        const val PERMISSION_READ_PRIVILEGED_PHONE_STATE: String = "android.permission.READ_PRIVILEGED_PHONE_STATE"

        /** Room for a burst of callbacks of every listener. */
        const val BUFFER_CAPACITY: Int = 64

        /** The longest wait for the answer to one cell request. */
        const val CELL_REQUEST_TIMEOUT_MS: Long = 10_000L

        /**
         * `TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_USER`, `..._CARRIER` and `..._ENABLE_2G`.
         * The power reason is left out: the framework changes it by itself for battery saving.
         */
        val ALLOWED_TYPE_REASONS: List<Int> = listOf(0, 2, 3)
    }
}

private const val TAG: String = "AndroidTelephonySource"

/** Runs a framework getter. A framework error gives null instead of a crash. */
private inline fun <T> guarded(read: () -> T): T? = try {
    read()
} catch (e: RuntimeException) {
    null
}

private fun connectionOf(status: Int): ConnectionStatus = when (status) {
    CellInfo.CONNECTION_PRIMARY_SERVING -> ConnectionStatus.PRIMARY
    CellInfo.CONNECTION_SECONDARY_SERVING -> ConnectionStatus.SECONDARY
    CellInfo.CONNECTION_NONE -> ConnectionStatus.NONE
    else -> ConnectionStatus.UNKNOWN
}

private fun channelConnectionOf(status: Int): ConnectionStatus = when (status) {
    PhysicalChannelConfig.CONNECTION_PRIMARY_SERVING -> ConnectionStatus.PRIMARY
    PhysicalChannelConfig.CONNECTION_SECONDARY_SERVING -> ConnectionStatus.SECONDARY
    else -> ConnectionStatus.UNKNOWN
}

/** Copies one framework cell. Cell types that the contract has no type for give null. */
private fun rawCell(info: CellInfo): RawCell? = guarded {
    cellOf(
        identity = info.cellIdentity,
        registered = info.isRegistered,
        connection = connectionOf(info.cellConnectionStatus),
        signal = info.cellSignalStrength,
    )
}

/**
 * Copies one framework cell identity with its signal. A missing signal, or a signal of another
 * type, gives the framework "unavailable" marker for every signal value. Identity types that the
 * contract has no type for (CDMA, TD-SCDMA) give null.
 */
private fun cellOf(
    identity: CellIdentity,
    registered: Boolean,
    connection: ConnectionStatus,
    signal: CellSignalStrength?,
): RawCell? = when (identity) {
    is CellIdentityNr -> RawCell.Nr(
        registered = registered,
        connection = connection,
        mcc = identity.mccString,
        mnc = identity.mncString,
        operatorLong = identity.operatorAlphaLong?.toString(),
        operatorShort = identity.operatorAlphaShort?.toString(),
        nci = identity.nci,
        tac = identity.tac,
        pci = identity.pci,
        nrarfcn = identity.nrarfcn,
        bands = identity.bands.toList(),
        signal = (signal as? CellSignalStrengthNr)?.let(::nrSignal) ?: NO_NR_SIGNAL,
    )
    is CellIdentityLte -> RawCell.Lte(
        registered = registered,
        connection = connection,
        mcc = identity.mccString,
        mnc = identity.mncString,
        operatorLong = identity.operatorAlphaLong?.toString(),
        operatorShort = identity.operatorAlphaShort?.toString(),
        ci = identity.ci,
        tac = identity.tac,
        pci = identity.pci,
        earfcn = identity.earfcn,
        bandwidthKhz = identity.bandwidth,
        bands = identity.bands.toList(),
        signal = (signal as? CellSignalStrengthLte)?.let(::lteSignal) ?: NO_LTE_SIGNAL,
    )
    is CellIdentityWcdma -> RawCell.Wcdma(
        registered = registered,
        connection = connection,
        mcc = identity.mccString,
        mnc = identity.mncString,
        operatorLong = identity.operatorAlphaLong?.toString(),
        operatorShort = identity.operatorAlphaShort?.toString(),
        cid = identity.cid,
        lac = identity.lac,
        psc = identity.psc,
        uarfcn = identity.uarfcn,
        signal = (signal as? CellSignalStrengthWcdma)?.let(::wcdmaSignal) ?: NO_WCDMA_SIGNAL,
    )
    is CellIdentityGsm -> RawCell.Gsm(
        registered = registered,
        connection = connection,
        mcc = identity.mccString,
        mnc = identity.mncString,
        operatorLong = identity.operatorAlphaLong?.toString(),
        operatorShort = identity.operatorAlphaShort?.toString(),
        cid = identity.cid,
        lac = identity.lac,
        bsic = identity.bsic,
        arfcn = identity.arfcn,
        signal = (signal as? CellSignalStrengthGsm)?.let(::gsmSignal) ?: NO_GSM_SIGNAL,
    )
    else -> null
}

/** `CellInfo.UNAVAILABLE`: the framework marker for a value that is not known. */
private const val UNAVAILABLE_VALUE: Int = Int.MAX_VALUE

private val NO_NR_SIGNAL = RawSignal.Nr(UNAVAILABLE_VALUE, UNAVAILABLE_VALUE, UNAVAILABLE_VALUE, UNAVAILABLE_VALUE)
private val NO_LTE_SIGNAL =
    RawSignal.Lte(UNAVAILABLE_VALUE, UNAVAILABLE_VALUE, UNAVAILABLE_VALUE, UNAVAILABLE_VALUE, UNAVAILABLE_VALUE)
private val NO_WCDMA_SIGNAL = RawSignal.Wcdma(UNAVAILABLE_VALUE, UNAVAILABLE_VALUE)
private val NO_GSM_SIGNAL = RawSignal.Gsm(UNAVAILABLE_VALUE, UNAVAILABLE_VALUE)

private fun nrSignal(signal: CellSignalStrengthNr): RawSignal.Nr =
    RawSignal.Nr(signal.ssRsrp, signal.ssRsrq, signal.ssSinr, signal.timingAdvanceMicros)

private fun lteSignal(signal: CellSignalStrengthLte): RawSignal.Lte =
    RawSignal.Lte(signal.rsrp, signal.rsrq, signal.rssnr, signal.rssi, signal.timingAdvance)

private fun wcdmaSignal(signal: CellSignalStrengthWcdma): RawSignal.Wcdma = RawSignal.Wcdma(signal.dbm, signal.ecNo)

private fun gsmSignal(signal: CellSignalStrengthGsm): RawSignal.Gsm = RawSignal.Gsm(signal.rssi, signal.timingAdvance)

private fun rawSignal(signal: CellSignalStrength): RawSignal? = guarded {
    when (signal) {
        is CellSignalStrengthNr -> nrSignal(signal)
        is CellSignalStrengthLte -> lteSignal(signal)
        is CellSignalStrengthWcdma -> wcdmaSignal(signal)
        is CellSignalStrengthGsm -> gsmSignal(signal)
        else -> null
    }
}

private fun rawChannel(config: PhysicalChannelConfig): RawChannel? = guarded {
    RawChannel(
        networkType = config.networkType,
        connection = channelConnectionOf(config.connectionStatus),
        pci = config.physicalCellId,
        bandwidthDownlinkKhz = config.cellBandwidthDownlinkKhz,
    )
}

/** The operator number, or null when the system refuses the read without the location permission. */
private fun operatorOf(context: Context, state: ServiceState): String? {
    if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
    ) {
        return null
    }
    return try {
        state.operatorNumeric
    } catch (e: SecurityException) {
        NjLog.w(TAG, "The operator number is not read: the system refused the location permission.", e)
        null
    }
}

/** Copies one service state. The registration records give the network type of each domain. */
// Without the location permission the framework gives no operator number, or refuses the read.
private fun rawServiceState(context: Context, state: ServiceState): RawServiceState? = guarded {
    try {
        val cellular = state.networkRegistrationInfoList.filter {
            it.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN
        }
        val voice = cellular.firstOrNull { (it.domain and NetworkRegistrationInfo.DOMAIN_CS) != 0 }
        val data = cellular.firstOrNull { (it.domain and NetworkRegistrationInfo.DOMAIN_PS) != 0 }
        val noneRegistered = cellular.isNotEmpty() && cellular.none(::isRegistered)
        val emergencyOffered = cellular.any { info ->
            guarded { info.availableServices }.orEmpty().contains(NetworkRegistrationInfo.SERVICE_TYPE_EMERGENCY)
        }
        RawServiceState(
            state = state.state,
            roaming = state.roaming,
            operatorNumeric = operatorOf(context, state),
            voiceNetworkType = voice?.accessNetworkTechnology ?: FrameworkNetworkType.UNKNOWN,
            dataNetworkType = data?.accessNetworkTechnology ?: FrameworkNetworkType.UNKNOWN,
            dataRegistered = data?.let(::isRegistered),
            searching = state.isSearching,
            emergencyAvailable = noneRegistered && emergencyOffered,
            rejectCause = rejectCauseOf(data, voice),
            registeredCell = registeredCellOf(data, voice),
            // The method exists from Android 15. The version check comes first, so an older phone
            // never calls it (a missing method is a linkage error, which guarded does not catch).
            nonTerrestrial = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                guarded { state.isUsingNonTerrestrialNetwork } == true,
        )
    } catch (e: SecurityException) {
        NjLog.w(TAG, "The service state is not read: the system refused it.", e)
        null
    }
}

/**
 * The cell of the first registered cellular record, packet-switched first, as a registered cell
 * without signal values. Null when no record is registered or has a cell. The framework removes
 * the cell when the app may not read the location.
 */
private fun registeredCellOf(vararg records: NetworkRegistrationInfo?): RawCell? =
    records.firstNotNullOfOrNull { info ->
        val identity = info?.takeIf(::isRegistered)?.let { guarded { it.cellIdentity } }
        identity?.let {
            guarded { cellOf(it, registered = true, connection = ConnectionStatus.UNKNOWN, signal = null) }
        }
    }

/**
 * The 3GPP reject cause of the first cellular record that is not registered and has one: the
 * packet-switched record first, then the circuit-switched one. Null when none has a cause.
 */
private fun rejectCauseOf(vararg records: NetworkRegistrationInfo?): Int? {
    // The method exists from Android 15. An older phone has no reject cause here.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
    return records.firstNotNullOfOrNull { info ->
        info?.takeUnless(::isRegistered)?.let { guarded { it.rejectCause } }?.takeIf { it > 0 }
    }
}

// isRegistered() is replaced by isNetworkRegistered() in newer releases, which the minimum
// release of the app does not have.
@Suppress("DEPRECATION")
private fun isRegistered(info: NetworkRegistrationInfo): Boolean = info.isRegistered
