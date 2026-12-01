package dev.nightjar.mast.backend.aosp.telephony

import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong

/** The framework marker for an unavailable Int value (`CellInfo.UNAVAILABLE`). */
internal const val UNAVAILABLE: Int = Int.MAX_VALUE

/** The framework marker for an unavailable Long value (`CellInfo.UNAVAILABLE_LONG`). */
internal const val UNAVAILABLE_LONG: Long = Long.MAX_VALUE

/** Access with telephony and every permission, except the ones set to false. */
internal fun fullAccess(
    telephony: Boolean = true,
    phoneState: Boolean = true,
    fineLocation: Boolean = true,
    backgroundLocation: Boolean = true,
    nonTerrestrialFlag: Boolean = true,
): TelephonyAccess = TelephonyAccess(
    telephony = telephony,
    phoneState = phoneState,
    fineLocation = fineLocation,
    backgroundLocation = backgroundLocation,
    precisePhoneState = true,
    nonTerrestrialFlag = nonTerrestrialFlag,
)

/** A stamper with a fixed clock and its own sequence counter. */
internal fun testStamper(elapsedNanos: () -> Long = { 1_000_000_000L }): EventStamper {
    val seq = AtomicLong(0)
    return EventStamper(
        source = Source.SOURCE_FW,
        nextSeq = { seq.incrementAndGet() },
        elapsedNanos = elapsedNanos,
        wallMillis = { 1_700_000_000_000L },
    )
}

/** A 5G standalone serving cell with the test network 001-01 and valid values everywhere. */
internal fun nrCell(
    registered: Boolean = true,
    connection: ConnectionStatus = ConnectionStatus.PRIMARY,
    mcc: String? = "001",
    mnc: String? = "01",
    nci: Long = 68_719_476_000L,
    tac: Int = 4_660,
    pci: Int = 503,
    nrarfcn: Int = 636_666,
    bands: List<Int> = listOf(78),
    signal: RawSignal.Nr = RawSignal.Nr(ssRsrp = -95, ssRsrq = -11, ssSinr = 12, timingAdvanceMicros = UNAVAILABLE),
): RawCell.Nr = RawCell.Nr(
    registered = registered,
    connection = connection,
    mcc = mcc,
    mnc = mnc,
    operatorLong = "Test Network",
    operatorShort = "Test",
    nci = nci,
    tac = tac,
    pci = pci,
    nrarfcn = nrarfcn,
    bands = bands,
    signal = signal,
)

/** An LTE cell with the test network 001-01 and valid values everywhere. */
internal fun lteCell(
    registered: Boolean = true,
    connection: ConnectionStatus = ConnectionStatus.PRIMARY,
    ci: Int = 256,
    tac: Int = 1,
    pci: Int = 101,
    earfcn: Int = 1_650,
    bandwidthKhz: Int = UNAVAILABLE,
    bands: List<Int> = listOf(3),
    signal: RawSignal.Lte = RawSignal.Lte(rsrp = -100, rsrq = -10, rssnr = 8, rssi = -70, timingAdvance = 5),
): RawCell.Lte = RawCell.Lte(
    registered = registered,
    connection = connection,
    mcc = "001",
    mnc = "01",
    operatorLong = "Test Network",
    operatorShort = "Test",
    ci = ci,
    tac = tac,
    pci = pci,
    earfcn = earfcn,
    bandwidthKhz = bandwidthKhz,
    bands = bands,
    signal = signal,
)

/** A WCDMA cell with the test network 001-01. */
internal fun wcdmaCell(
    registered: Boolean = true,
    signal: RawSignal.Wcdma = RawSignal.Wcdma(rscp = -90, ecNo = -8),
): RawCell.Wcdma = RawCell.Wcdma(
    registered = registered,
    connection = ConnectionStatus.UNKNOWN,
    mcc = "001",
    mnc = "01",
    operatorLong = null,
    operatorShort = null,
    cid = 40_000,
    lac = 300,
    psc = 200,
    uarfcn = 10_700,
    signal = signal,
)

/** A GSM cell with the test network 001-01. */
internal fun gsmCell(
    registered: Boolean = true,
    signal: RawSignal.Gsm = RawSignal.Gsm(rssi = -80, timingAdvance = 3),
): RawCell.Gsm = RawCell.Gsm(
    registered = registered,
    connection = ConnectionStatus.UNKNOWN,
    mcc = "001",
    mnc = "01",
    operatorLong = null,
    operatorShort = null,
    cid = 1_234,
    lac = 300,
    bsic = 21,
    arfcn = 60,
    signal = signal,
)

/** A service state on the test network 001-01, in service on LTE for voice and data. */
internal fun serviceState(
    state: Int = FrameworkServiceState.IN_SERVICE,
    roaming: Boolean = false,
    operatorNumeric: String? = "00101",
    voiceNetworkType: Int = FrameworkNetworkType.LTE,
    dataNetworkType: Int = FrameworkNetworkType.LTE,
    dataRegistered: Boolean? = true,
    searching: Boolean = false,
    emergencyAvailable: Boolean = false,
    rejectCause: Int? = null,
    registeredCell: RawCell? = null,
    nonTerrestrial: Boolean = false,
): TelephonyUpdate.Service = TelephonyUpdate.Service(
    RawServiceState(
        state = state,
        roaming = roaming,
        operatorNumeric = operatorNumeric,
        voiceNetworkType = voiceNetworkType,
        dataNetworkType = dataNetworkType,
        dataRegistered = dataRegistered,
        searching = searching,
        emergencyAvailable = emergencyAvailable,
        rejectCause = rejectCause,
        registeredCell = registeredCell,
        nonTerrestrial = nonTerrestrial,
    ),
)

/** The service state in airplane mode: radio off, no registration. */
internal fun airplaneMode(): TelephonyUpdate.Service = serviceState(
    state = FrameworkServiceState.POWER_OFF,
    operatorNumeric = null,
    voiceNetworkType = FrameworkNetworkType.UNKNOWN,
    dataNetworkType = FrameworkNetworkType.UNKNOWN,
    dataRegistered = false,
)

/** The service state with no service and no search. */
internal fun noService(): TelephonyUpdate.Service = serviceState(
    state = FrameworkServiceState.OUT_OF_SERVICE,
    operatorNumeric = null,
    voiceNetworkType = FrameworkNetworkType.UNKNOWN,
    dataNetworkType = FrameworkNetworkType.UNKNOWN,
    dataRegistered = false,
)

/**
 * A [TelephonySource] for tests. Each subscription has its own update channel, so a test sends
 * framework callbacks one by one. It records how many callback registrations are open.
 */
internal class FakeTelephonySource(
    var access: TelephonyAccess = fullAccess(),
    var subscriptions: SubscriptionsRead = SubscriptionsRead.Active(emptyList()),
) : TelephonySource {
    val subscriptionTriggers = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    private val channels = HashMap<Int, Channel<TelephonyUpdate>>()
    private val openRegistrations = HashMap<Int, Int>()
    val registrationCount = HashMap<Int, Int>()
    var allowedNetworkTypes: (Int) -> Map<Int, Long>? = { null }
    var allowedTypesReads: Int = 0
    var subscriptionReadError: RuntimeException? = null
    var droppedCount: Long = 0

    override fun access(): TelephonyAccess = access

    /** The cell access change events of the source. A test emits into it. */
    val accessChangeEvents = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    override fun accessChanges(): Flow<Unit> = accessChangeEvents

    /** Replaces [subscriptionTriggers], for example with a flow that ends at once. */
    var subscriptionChangesFlow: Flow<Unit>? = null

    /** The highest number of registrations of one subscription that were open at the same time. */
    val maxOpen = HashMap<Int, Int>()

    override fun subscriptionChanges(): Flow<Unit> = subscriptionChangesFlow ?: subscriptionTriggers

    override fun readSubscriptions(): SubscriptionsRead {
        subscriptionReadError?.let { throw it }
        return subscriptions
    }

    override fun updates(subscriptionId: Int): Flow<TelephonyUpdate> = flow {
        val opened = (openRegistrations[subscriptionId] ?: 0) + 1
        openRegistrations[subscriptionId] = opened
        maxOpen[subscriptionId] = maxOf(maxOpen[subscriptionId] ?: 0, opened)
        registrationCount[subscriptionId] = (registrationCount[subscriptionId] ?: 0) + 1
        try {
            emitAll(channel(subscriptionId).receiveAsFlow())
        } finally {
            openRegistrations[subscriptionId] = (openRegistrations[subscriptionId] ?: 1) - 1
        }
    }

    override fun readAllowedNetworkTypes(subscriptionId: Int): Map<Int, Long>? {
        allowedTypesReads++
        return allowedNetworkTypes(subscriptionId)
    }

    override val dropped: Long
        get() = droppedCount

    /** The answer to each cell request of a subscription. No cell by default. */
    var cellAnswer: (Int) -> List<RawCell>? = { null }

    /** The number of cell requests per subscription. */
    val cellRequests = HashMap<Int, Int>()

    override suspend fun requestCells(subscriptionId: Int): List<RawCell>? {
        cellRequests[subscriptionId] = (cellRequests[subscriptionId] ?: 0) + 1
        return cellAnswer(subscriptionId)
    }

    /** Delivers [update] as a framework callback of subscription [subscriptionId]. */
    fun send(subscriptionId: Int, update: TelephonyUpdate) {
        channel(subscriptionId).trySend(update)
    }

    /** Ends the callbacks of [subscriptionId] with a framework error. */
    fun fail(subscriptionId: Int, error: RuntimeException) {
        channel(subscriptionId).close(error)
    }

    /** The number of open callback registrations of [subscriptionId]. */
    fun open(subscriptionId: Int): Int = openRegistrations[subscriptionId] ?: 0

    private fun channel(subscriptionId: Int): Channel<TelephonyUpdate> =
        channels.getOrPut(subscriptionId) { Channel(Channel.UNLIMITED) }
}
