package dev.nightjar.mast.backend.aosp.telephony

// Framework readings exactly as the Android telephony API returns them, before any filtering.
// The Android source copies the getters into these types, so the mappers and the trackers can
// be tested without the framework. An unavailable value keeps its framework marker (for example
// Integer.MAX_VALUE); only the mappers decide what is a real value.

/** The connection status of a cell, from `CellInfo.getCellConnectionStatus()`. */
internal enum class ConnectionStatus {
    /** The primary serving cell. */
    PRIMARY,

    /** A secondary serving cell (carrier aggregation or the 5G leg of non-standalone). */
    SECONDARY,

    /** The phone is not connected to the cell. */
    NONE,

    /** The framework does not report a status. */
    UNKNOWN,
}

/** The signal part of one framework cell or signal-strength reading. Raw framework values. */
internal sealed interface RawSignal {
    /** `CellSignalStrengthNr`: SS-RSRP, SS-RSRQ, SS-SINR (dBm, dB, dB), timing advance in µs. */
    data class Nr(val ssRsrp: Int, val ssRsrq: Int, val ssSinr: Int, val timingAdvanceMicros: Int) : RawSignal

    /** `CellSignalStrengthLte`: RSRP, RSRQ, RSSNR, RSSI (dBm, dB, dB, dBm) and timing advance. */
    data class Lte(val rsrp: Int, val rsrq: Int, val rssnr: Int, val rssi: Int, val timingAdvance: Int) : RawSignal

    /** `CellSignalStrengthWcdma`: RSCP (dBm, from `getDbm()`) and Ec/No (dB). */
    data class Wcdma(val rscp: Int, val ecNo: Int) : RawSignal

    /** `CellSignalStrengthGsm`: RSSI (dBm) and timing advance. */
    data class Gsm(val rssi: Int, val timingAdvance: Int) : RawSignal
}

/**
 * One framework `CellInfo`. The identity strings are null when the framework returns none.
 * The operator names never contain a subscriber identity, only the network name.
 */
internal sealed interface RawCell {
    val registered: Boolean
    val connection: ConnectionStatus
    val mcc: String?
    val mnc: String?
    val operatorLong: String?
    val operatorShort: String?
    val signal: RawSignal

    /** `CellInfoNr` with `CellIdentityNr`. */
    data class Nr(
        override val registered: Boolean,
        override val connection: ConnectionStatus,
        override val mcc: String?,
        override val mnc: String?,
        override val operatorLong: String?,
        override val operatorShort: String?,
        val nci: Long,
        val tac: Int,
        val pci: Int,
        val nrarfcn: Int,
        val bands: List<Int>,
        override val signal: RawSignal.Nr,
    ) : RawCell

    /** `CellInfoLte` with `CellIdentityLte`. [bandwidthKhz] is the identity bandwidth. */
    data class Lte(
        override val registered: Boolean,
        override val connection: ConnectionStatus,
        override val mcc: String?,
        override val mnc: String?,
        override val operatorLong: String?,
        override val operatorShort: String?,
        val ci: Int,
        val tac: Int,
        val pci: Int,
        val earfcn: Int,
        val bandwidthKhz: Int,
        val bands: List<Int>,
        override val signal: RawSignal.Lte,
    ) : RawCell

    /** `CellInfoWcdma` with `CellIdentityWcdma`. */
    data class Wcdma(
        override val registered: Boolean,
        override val connection: ConnectionStatus,
        override val mcc: String?,
        override val mnc: String?,
        override val operatorLong: String?,
        override val operatorShort: String?,
        val cid: Int,
        val lac: Int,
        val psc: Int,
        val uarfcn: Int,
        override val signal: RawSignal.Wcdma,
    ) : RawCell

    /** `CellInfoGsm` with `CellIdentityGsm`. */
    data class Gsm(
        override val registered: Boolean,
        override val connection: ConnectionStatus,
        override val mcc: String?,
        override val mnc: String?,
        override val operatorLong: String?,
        override val operatorShort: String?,
        val cid: Int,
        val lac: Int,
        val bsic: Int,
        val arfcn: Int,
        override val signal: RawSignal.Gsm,
    ) : RawCell
}

/**
 * One framework `PhysicalChannelConfig`. [networkType] is a `TelephonyManager.NETWORK_TYPE_*`
 * value. [pci] and [bandwidthDownlinkKhz] keep the framework markers for unknown values.
 */
internal data class RawChannel(
    val networkType: Int,
    val connection: ConnectionStatus,
    val pci: Int,
    val bandwidthDownlinkKhz: Int,
)

/**
 * One framework `ServiceState`.
 *
 * @property state `ServiceState.getState()`: in service, out of service, emergency only or
 *   power off (airplane mode or radio off).
 * @property roaming `ServiceState.getRoaming()`.
 * @property operatorNumeric `ServiceState.getOperatorNumeric()`: MCC and MNC digits, or null.
 * @property voiceNetworkType The access technology of the circuit-switched cellular
 *   registration, as a `TelephonyManager.NETWORK_TYPE_*` value. 0 when none is reported.
 * @property dataNetworkType The same for the packet-switched cellular registration.
 * @property dataRegistered True or false from the packet-switched cellular registration, or null
 *   when the framework reports no such registration record.
 * @property searching `ServiceState.isSearching()`.
 * @property emergencyAvailable True when no cellular registration record (voice or data) is
 *   registered and at least one of them lists the emergency service in
 *   `NetworkRegistrationInfo.getAvailableServices()`. False when that is not known.
 * @property rejectCause The 3GPP reject cause (`NetworkRegistrationInfo.getRejectCause()`) of a
 *   cellular record that is not registered, packet-switched first. Null when no such record has
 *   a cause above 0.
 * @property registeredCell The cell of the registered cellular record
 *   (`NetworkRegistrationInfo.getCellIdentity()`), packet-switched first, as a registered cell
 *   without signal values. Null when no record is registered, when the record has no cell, or
 *   when the framework removed the cell because the app may not read the location.
 * @property nonTerrestrial `ServiceState.isUsingNonTerrestrialNetwork()`: the SIM uses a
 *   satellite (NTN) network. Always false before Android 15, where the framework has no such
 *   value.
 */
internal data class RawServiceState(
    val state: Int,
    val roaming: Boolean,
    val operatorNumeric: String?,
    val voiceNetworkType: Int,
    val dataNetworkType: Int,
    val dataRegistered: Boolean?,
    val searching: Boolean,
    val emergencyAvailable: Boolean = false,
    val rejectCause: Int? = null,
    val registeredCell: RawCell? = null,
    val nonTerrestrial: Boolean = false,
)

/** The telephony callbacks that the source registers for each subscription. */
public enum class TelephonyListener {
    CELL_INFO,
    SIGNAL_STRENGTHS,
    SERVICE_STATE,
    DISPLAY_INFO,
    PHYSICAL_CHANNELS,
}

/** One framework callback for one subscription, in the order the framework delivered it. */
internal sealed interface TelephonyUpdate {
    /** `CellInfoListener`: every cell the phone sees now. Cells of other types are left out. */
    data class Cells(val cells: List<RawCell>) : TelephonyUpdate

    /** `SignalStrengthsListener`: the signal of the serving cells, one entry per type. */
    data class Signals(val signals: List<RawSignal>) : TelephonyUpdate

    /** `ServiceStateListener`. */
    data class Service(val state: RawServiceState) : TelephonyUpdate

    /**
     * `DisplayInfoListener`: the data network type and its override (for example 5G
     * non-standalone over LTE), as `TelephonyManager.NETWORK_TYPE_*` and
     * `TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_*` values.
     */
    data class Display(val networkType: Int, val overrideNetworkType: Int) : TelephonyUpdate

    /** `PhysicalChannelConfigListener`. */
    data class Channels(val channels: List<RawChannel>) : TelephonyUpdate

    /**
     * Sent once after the registration of the callbacks: the listeners that could not register,
     * usually because a permission is missing. Empty when all registered.
     */
    data class Listeners(val failed: Set<TelephonyListener>) : TelephonyUpdate
}

/** An active subscription and its logical SIM slot. */
internal data class ActiveSubscription(val subscriptionId: Int, val slot: Int)

/** The result of one read of the active subscriptions. */
internal sealed interface SubscriptionsRead {
    /** The active subscriptions. Empty when no SIM is active. */
    data class Active(val subscriptions: List<ActiveSubscription>) : SubscriptionsRead

    /** The app does not hold the phone-state permission. */
    data object PermissionDenied : SubscriptionsRead

    /** The read did not complete, for example while the telephony process restarts. */
    data object Failed : SubscriptionsRead
}

/** What the app may read from the telephony framework now. */
internal data class TelephonyAccess(
    /** The phone has a cellular radio and the telephony services exist. */
    val telephony: Boolean,
    /** `READ_PHONE_STATE`: subscriptions, service state and display info. */
    val phoneState: Boolean,
    /** `ACCESS_FINE_LOCATION`: cell identities, while the app is in the foreground. */
    val fineLocation: Boolean,
    /**
     * `ACCESS_BACKGROUND_LOCATION`: cell identities also while the app is in the background.
     * Without it the framework gives no cells to a background app and silently drops a cell
     * listener that registers from the background.
     */
    val backgroundLocation: Boolean,
    /** `READ_PRECISE_PHONE_STATE`: physical channel configuration (bandwidth). */
    val precisePhoneState: Boolean,
    /**
     * The service state tells whether the SIM uses a satellite (NTN) network. Android 15 and
     * later only.
     */
    val nonTerrestrialFlag: Boolean = false,
)
