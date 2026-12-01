package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * An in-memory [HealthFeed].
 *
 * [coverage] comes from a coverage model: the time before [CoverageModel.monitoredSinceMs] and
 * the blind spans are blind, the time after [CoverageModel.nowMs] is still to come, and all other
 * time is seen. Days are in [zone]. A bad day range throws at the call, before a flow exists.
 */
public class FakeHealthFeed(
    initial: HealthStatus = startingHealth(),
    coverage: CoverageModel = CoverageModel(monitoredSinceMs = 0, nowMs = 0, blindSpans = emptyList()),
    private val zone: ZoneId = ZoneOffset.UTC,
) : HealthFeed {
    private val healthState = MutableStateFlow(initial)
    private val coverageState = MutableStateFlow(coverage)

    override fun health(): Flow<HealthStatus> = healthState.asStateFlow()

    override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> {
        ReadLimits.days(from, to)
        return coverageState.map { model -> model.coverage(from, to, zone) }.distinctUntilChanged()
    }

    /** Replaces the health. */
    public fun setHealth(health: HealthStatus) {
        healthState.value = health
    }

    /** Replaces the coverage model. */
    public fun setCoverage(coverage: CoverageModel) {
        coverageState.value = coverage
    }

    /**
     * The data behind [coverage].
     *
     * @property monitoredSinceMs When monitoring started. Time before it is blind.
     * @property nowMs The current time. Time after it is neither seen nor blind.
     * @property blindSpans The spans when the app could not see the modem, in time order, with no
     *   overlap.
     */
    public data class CoverageModel(
        public val monitoredSinceMs: Long,
        public val nowMs: Long,
        public val blindSpans: List<TimeSpan>,
    ) {
        init {
            require(monitoredSinceMs >= 0 && nowMs >= 0) { "Times cannot be negative." }
            checkOrdered(blindSpans, "Blind spans")
        }

        /** Returns the coverage of the days from [from] to [to] in [zone]. */
        public fun coverage(from: LocalDate, to: LocalDate, zone: ZoneId): Coverage {
            val range = daysSpan(from, to, zone)
            // Only past time counts. A range in the future gives an empty window.
            val pastEnd = nowMs.coerceIn(range.startMs, range.endMs)
            val past = TimeSpan(range.startMs, pastEnd)
            val beforeMonitoring = TimeSpan(0, monitoredSinceMs)
            val blind = clipAndMerge(blindSpans + beforeMonitoring, past)
            val blindMs = blind.fold(0L) { sum, span -> saturatingAdd(sum, span.durationMs) }
            val seenMs = (past.durationMs - blindMs).coerceAtLeast(0)
            return Coverage(
                from = from,
                to = to,
                seenMs = seenMs,
                blindSpans = blind,
                measuredFromMs = past.startMs,
                measuredToMs = past.endMs,
            )
        }
    }

    public companion object {
        /** A feed seeded with the design health screen: monitoring live, one blind minute on Friday at 22:15. */
        public fun seeded(): FakeHealthFeed = FakeHealthFeed(
            initial = DesignSeed.health(),
            coverage = CoverageModel(
                monitoredSinceMs = DesignSeed.MONITORED_SINCE_MS,
                nowMs = DesignSeed.NOW_MS,
                blindSpans = DesignSeed.blindSpans(),
            ),
            zone = DesignSeed.ZONE,
        )

        /** The health before the data sources report: monitoring starting, every state unknown. */
        public fun startingHealth(): HealthStatus = HealthStatus(
            monitoring = MonitoringState.STARTING,
            bridge = SourceState.UNKNOWN,
            modemData = SourceState.UNKNOWN,
            updatedMs = 0,
        )
    }
}
