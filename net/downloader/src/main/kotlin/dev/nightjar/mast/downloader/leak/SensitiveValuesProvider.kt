package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.audit.SensitiveValues
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The source of the current [SensitiveSet]. */
public fun interface SensitiveSetSource {
    /** The current snapshot, or null when there is none or it is too old. Null blocks every request. */
    public fun snapshot(): SensitiveSet?
}

/**
 * Builds the sensitive values from the store and the SIM identifiers, and keeps them in memory only:
 * - the cell keys, cell identities, area codes and (physical cell identity, channel number) pairs
 *   of the cells seen in the last 30 days;
 * - the latitudes and longitudes of the location fixes of the last 7 days;
 * - the IMSI, IMEI, ICCID and MSISDN of the phone.
 *
 * [start] builds the set at once and then at each change of the places or the fixes. No timer
 * builds it. A request that finds the set older than [REFRESH_MS] starts one build and goes on
 * with the set it has. A failed build waits for the next change or the next request. The
 * old set stays in use until it is older than [MAX_AGE_MS]. After that [snapshot] returns null and
 * the leak scanner blocks every request, because unknown values are not safe.
 *
 * As a [SensitiveValues] it gives the values the request log masks. It throws when there is no
 * current snapshot, which makes the request auditor block the request.
 *
 * Nothing here writes, logs or sends a value.
 */
public class SensitiveValuesProvider(
    private val cells: CellDao,
    private val locations: LocationDao,
    private val identifiers: DeviceIdentifiers,
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val monoMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    private val maxCells: Int = MAX_CELLS,
    private val maxFixes: Int = MAX_FIXES,
) : SensitiveSetSource,
    SensitiveValues {

    init {
        require(maxCells > 0 && maxFixes > 0) { "The limits must be positive." }
    }

    @Volatile
    private var latest: SensitiveSet? = null

    private val mutex = Mutex()

    // Builds that a request asks for. Several requests while one build runs give one more build.
    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override fun snapshot(): SensitiveSet? {
        val set = latest ?: return null
        val age = monoMs() - set.builtAtMonoMs
        // An old set, or one from another clock, is built again: this request starts one build.
        if (age !in 0..REFRESH_MS) requests.tryEmit(Unit)
        return if (age in 0..MAX_AGE_MS) set else null
    }

    override fun current(): Collection<String> {
        val set = checkNotNull(snapshot()) { "The sensitive values are not loaded." }
        return set.maskValues
    }

    /**
     * Builds a new snapshot now and makes it the current one. Calls do not overlap. A failure throws
     * and leaves the current snapshot as it was.
     */
    public suspend fun refresh(): SensitiveSet = mutex.withLock {
        val now = wallMs()
        val cellRows = cells.cellsSeenSince(now - CELL_WINDOW_MS)
        // Fixes with a time after now (a clock change) are sensitive too.
        val fixRows = locations.fixes(now - FIX_WINDOW_MS, Long.MAX_VALUE)
        val ids = identifiers.current()
        build(cellRows, fixRows, ids).also { latest = it }
    }

    /**
     * Builds the set now, then again at each element of [changes] (the places or fixes changed, so
     * the set must change). An old set is built again when a request finds it (see [snapshot]).
     * Each build runs at once on its event; no timer and no wait. A change that comes while a build
     * runs gives one more build. A failed build waits for the next change or request. Runs in
     * [scope] until [scope] ends.
     */
    public fun start(scope: CoroutineScope, changes: Flow<Unit> = emptyFlow()): Job = scope.launch {
        safeRefresh()
        merge(changes, requests).conflate().collect { safeRefresh() }
    }

    private suspend fun safeRefresh() {
        try {
            refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // The next change or the next request builds again.
        }
    }

    private fun build(
        cellRows: List<CellRow>,
        fixRows: List<LocationFixRow>,
        ids: DeviceIdentifierValues,
    ): SensitiveSet {
        val builder = SensitiveSetBuilder()
        addIdentifiers(builder, ids)
        val usedCells = cellRows.sortedByDescending { it.lastSeenMs }.take(maxCells)
        for (cell in usedCells) addCell(builder, cell)
        val usedFixes = fixRows.sortedByDescending { it.tsMs }.take(maxFixes)
        for (fix in usedFixes) {
            builder.addCoordinate(fix.lat, MAX_LAT)
            builder.addCoordinate(fix.lon, MAX_LON)
        }
        return builder.build(
            builtAtMonoMs = monoMs(),
            droppedCells = cellRows.size - usedCells.size,
            droppedFixes = fixRows.size - usedFixes.size,
        )
    }

    private fun addIdentifiers(builder: SensitiveSetBuilder, ids: DeviceIdentifierValues) {
        for (imsi in ids.imsi.take(MAX_IDS)) builder.addNumber(Tokens.digitsOf(imsi), LeakKind.Imsi)
        for (imei in ids.imei.take(MAX_IDS)) {
            val digits = Tokens.digitsOf(imei)
            builder.addNumber(digits, LeakKind.Imei)
            // The IMEI without its check digit, and without the version digits of an IMEISV.
            if (digits.length > IMEI_BODY_DIGITS) builder.addNumber(digits.take(IMEI_BODY_DIGITS), LeakKind.Imei)
        }
        for (iccid in ids.iccid.take(MAX_IDS)) {
            builder.addNumber(Tokens.digitsOf(iccid.trim().trimEnd('F', 'f')), LeakKind.Iccid)
        }
        for (msisdn in ids.msisdn.take(MAX_IDS)) {
            val digits = Tokens.digitsOf(msisdn)
            builder.addNumber(digits, LeakKind.Msisdn)
            // The national number without the country code.
            if (digits.length > NATIONAL_DIGITS) builder.addNumber(digits.takeLast(NATIONAL_DIGITS), LeakKind.Msisdn)
        }
    }

    private fun addCell(builder: SensitiveSetBuilder, cell: CellRow) {
        builder.addCellKey(cell.cellKey)
        cell.cid?.let { builder.addNumber(it, LeakKind.CellId) }
        cell.tacLac?.let { builder.addNumber(it, LeakKind.AreaCode) }
        val pci = cell.pci
        val arfcn = cell.arfcn
        if (pci != null && arfcn != null) builder.addPciArfcn(pci, arfcn)
        cell.mcc?.let { builder.allowCountryCode(it) }
    }

    public companion object {
        /** Cells seen in this window are sensitive: 30 days. */
        public const val CELL_WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1000

        /** Location fixes in this window are sensitive: 7 days. */
        public const val FIX_WINDOW_MS: Long = 7L * 24 * 60 * 60 * 1000

        /** The age after which a request starts a new build: one hour. */
        public const val REFRESH_MS: Long = 60L * 60 * 1000

        /** The oldest set that is used: two hours. An older set blocks every request. */
        public const val MAX_AGE_MS: Long = 2 * REFRESH_MS

        /** The most cells in one set, the most recently seen first. */
        public const val MAX_CELLS: Int = 20_000

        /** The most location fixes in one set, the newest first. */
        public const val MAX_FIXES: Int = 20_000

        /** The most identifiers of each kind that are read. */
        public const val MAX_IDS: Int = 8

        private const val IMEI_BODY_DIGITS = 14
        private const val NATIONAL_DIGITS = 10
        private const val MAX_LAT = 90.0
        private const val MAX_LON = 180.0
        private const val NANOS_PER_MS = 1_000_000L
    }
}
