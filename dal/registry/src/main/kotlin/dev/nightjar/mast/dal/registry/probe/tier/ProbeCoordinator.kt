package dev.nightjar.mast.dal.registry.probe.tier

import dev.nightjar.mast.dal.api.provider.ModemInfoProvider
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.probe.checks.CapabilityProbe
import dev.nightjar.mast.dal.registry.probe.checks.CheckResult
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.Evidence
import dev.nightjar.mast.dal.registry.probe.checks.OtaLogMode
import dev.nightjar.mast.dal.registry.probe.checks.OtaLogResult
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeLimit
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReport
import dev.nightjar.mast.dal.registry.profile.ProfileSelection
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Stores the probe record as text. The app supplies it, for example a file in app storage that is
 * written to a temporary file and then renamed. A method may throw; the coordinator then works on
 * without a stored record.
 */
interface ProbeRecordStore {
    /** The stored text, or null when nothing is stored. */
    suspend fun read(): String?

    /** Replaces the stored text. */
    suspend fun write(text: String)
}

/** The result of [ProbeCoordinator.probeIfNeeded]. */
sealed interface ProbeRunResult {
    /** No trigger applies. [record] is the stored record, or null when none could be read. */
    data class Skipped(val record: ProbeRecord?) : ProbeRunResult

    /**
     * The probe ran.
     *
     * @property record The new record.
     * @property saved False when the store did not accept the record. The registry has the new
     *   results also then.
     */
    data class Ran(val record: ProbeRecord, val saved: Boolean) : ProbeRunResult
}

/** The result of [ProbeCoordinator.recheckOtaLogModeIfUnknown]. */
sealed interface OtaRecheckResult {
    /** No record exists, or its log mode is already known. Nothing ran. */
    data object NotNeeded : OtaRecheckResult

    /** A background check runs already. Nothing more ran. */
    data object AlreadyRunning : OtaRecheckResult

    /** Every background check gave an unknown mode. The record did not change. */
    data class StillUnknown(val last: OtaLogResult) : OtaRecheckResult

    /** A new probe ran while the background check ran. Its record stays and the result is dropped. */
    data class Superseded(val result: OtaLogResult) : OtaRecheckResult

    /** The mode is known now. The record, the tier and the registry are updated. */
    data class Updated(val record: ProbeRecord, val saved: Boolean) : OtaRecheckResult
}

/**
 * Runs the capability probe when a trigger applies, assigns the tier, publishes the results to
 * the registry, records the diff against the previous record and stores the new record.
 *
 * Triggers: first run, a new build fingerprint, a new extended modem build identifier, a new app
 * API level, and a user request from Health or Research (see [ReprobeTriggers]). Only one probe
 * runs at a time.
 *
 * @param appApiLevel The app API level for the trigger check.
 * @param readTimeout The limit for each store access and for the modem build read.
 */
class ProbeCoordinator(
    private val probe: CapabilityProbe,
    private val registry: CapabilityRegistry,
    private val store: ProbeRecordStore,
    private val modemInfo: ModemInfoProvider,
    private val appApiLevel: Int,
    private val readTimeout: Duration = DEFAULT_READ_TIMEOUT,
) {
    private val mutex = Mutex()
    private val recheckRunning = AtomicBoolean(false)
    private val recordState = MutableStateFlow<ProbeRecord?>(null)

    init {
        require(appApiLevel >= 0) { "appApiLevel must not be negative: $appApiLevel" }
        require(readTimeout.isPositive() && readTimeout.isFinite()) { "readTimeout must be positive: $readTimeout" }
    }

    /** The current record, for Health. Null until a record is read or made. */
    val record: StateFlow<ProbeRecord?> = recordState.asStateFlow()

    /**
     * Probes when a trigger applies. [fingerprint] is `Build.FINGERPRINT` (null when it cannot be
     * read), [selection] the profile selection of this phone, and [userRequest] true when the user
     * asked for the probe.
     *
     * Without a trigger, the stored record is published to the registry, so the registry has the
     * last results after an app start.
     */
    suspend fun probeIfNeeded(
        fingerprint: String?,
        selection: ProfileSelection?,
        userRequest: Boolean = false,
    ): ProbeRunResult = mutex.withLock {
        val previous = recordState.value ?: loadRecord()
        val current = ProbeTriggerState.of(fingerprint, readExtBuildId(), appApiLevel)
        val reasons = ReprobeTriggers.reasons(previous?.trigger, current, userRequest)
        if (reasons.isEmpty()) {
            if (previous != null) {
                ProbePublisher.publish(previous.report, registry)
                recordState.value = previous
            }
            return@withLock ProbeRunResult.Skipped(previous)
        }
        val report = probe.run(selection?.profile?.profile)
        val tier = TierRules.assign(report, selection)
        val diff = ProbeDiffer.diff(previous?.report, previous?.tier?.tier, report, tier.tier)
        val record = ProbeRecord(report, tier, current, reasons, diff)
        ProbePublisher.publish(report, registry)
        recordState.value = record
        ProbeRunResult.Ran(record, save(record))
    }

    /**
     * When the current record has an unknown log mode, checks the mode at once and then at each
     * element of [triggers] (events that bring modem log traffic), until it is known or six checks
     * ran. There is no timer. At most one background check runs at a time. A known mode updates
     * the record, the tier and the registry, and records the diff. [selection] is the profile
     * selection for the tier.
     */
    suspend fun recheckOtaLogModeIfUnknown(
        selection: ProfileSelection?,
        triggers: Flow<Unit> = emptyFlow(),
    ): OtaRecheckResult {
        val start = mutex.withLock { recordState.value ?: loadRecord()?.also { recordState.value = it } }
        if (start == null || start.report.facts.otaLogMode != OtaLogMode.UNKNOWN) return OtaRecheckResult.NotNeeded
        if (!recheckRunning.compareAndSet(false, true)) return OtaRecheckResult.AlreadyRunning
        try {
            val result = probe.recheckOtaLogMode(triggers)
            if (result.mode == OtaLogMode.UNKNOWN) return OtaRecheckResult.StillUnknown(result)
            return mutex.withLock {
                val latest = recordState.value
                // Apply the result only to the record it was started for.
                if (latest == null || latest.report != start.report) {
                    return@withLock OtaRecheckResult.Superseded(result)
                }
                val report = withOtaResult(latest.report, result)
                val tier = TierRules.assign(report, selection)
                val diff = ProbeDiffer.diff(latest.report, latest.tier.tier, report, tier.tier)
                val record = ProbeRecord(report, tier, latest.trigger, listOf(ReprobeReason.OTA_LOG_MODE_RECHECK), diff)
                ProbePublisher.publish(report, registry)
                recordState.value = record
                OtaRecheckResult.Updated(record, save(record))
            }
        } finally {
            recheckRunning.set(false)
        }
    }

    private fun withOtaResult(report: ProbeReport, result: OtaLogResult): ProbeReport {
        val status = when (result.mode) {
            OtaLogMode.PLAINTEXT -> CheckStatus.SUPPORTED
            OtaLogMode.ENCRYPTED -> CheckStatus.NOT_SUPPORTED
            OtaLogMode.UNKNOWN -> CheckStatus.UNKNOWN
        }
        val evidence = Evidence.cleanOr("background check: ${result.evidence}", "background check")
        val checks = report.checks.map {
            if (it.check == ProbeCheck.OTA_LOG_MODE) CheckResult(it.check, status, evidence, 0) else it
        }
        return report.copy(
            checks = checks,
            facts = report.facts.copy(otaLogMode = result.mode),
            limits = ProbeLimit.from(checks),
        )
    }

    private suspend fun loadRecord(): ProbeRecord? = bounded { store.read() }?.let(ProbeRecordJson::decode)

    private suspend fun save(record: ProbeRecord): Boolean =
        bounded { store.write(ProbeRecordJson.encode(record)) } != null

    private suspend fun readExtBuildId(): String? = bounded { modemInfo.buildInfo().ext_build_id }

    /** Runs [block] within [readTimeout]. A timeout or an error gives null. Cancellation goes on. */
    private suspend fun <T : Any> bounded(block: suspend () -> T?): T? = try {
        withTimeoutOrNull(readTimeout) { block() }
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        /** The default limit for each store access and the modem build read. */
        val DEFAULT_READ_TIMEOUT: Duration = 2.seconds
    }
}
