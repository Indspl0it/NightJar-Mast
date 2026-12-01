package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.detection.BlindSpot
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.MonitoringGap
import dev.nightjar.mast.core.api.service.detection.PinResult
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.core.api.service.detection.RecorderControl
import dev.nightjar.mast.core.api.service.detection.StorageUsage
import dev.nightjar.mast.core.api.service.platform.Clock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow

/**
 * An in-memory [HealthRegistry].
 *
 * - A component ID must be non-blank and at most [HealthRegistry.MAX_COMPONENT_ID] characters; a
 *   report with another ID is ignored and counted in [droppedReports]. A report for a new component
 *   beyond [HealthRegistry.MAX_COMPONENTS] is ignored and counted too.
 * - [blindSpots] has one entry, oldest first, for each component that is not live and for each
 *   [expect]ed component that has not reported yet. A blind spot starts when the component stops
 *   being live and keeps that start while it stays not live.
 */
public class FakeHealthRegistry(private val clock: Clock = FakeClock()) : HealthRegistry {
    private val lock = Any()
    private val statusFlow = MutableStateFlow<Map<String, PipelineHealth>>(emptyMap())
    private val blindFlow = MutableStateFlow<List<BlindSpot>>(emptyList())
    private val expected = LinkedHashMap<String, Long>()
    private val notLiveSince = HashMap<String, Long>()
    private var dropped = 0L

    override val statuses: StateFlow<Map<String, PipelineHealth>> = statusFlow.asStateFlow()
    override val blindSpots: StateFlow<List<BlindSpot>> = blindFlow.asStateFlow()

    /** The number of ignored reports. */
    public val droppedReports: Long
        get() = synchronized(lock) { dropped }

    /** Declares that [component] should report. Until it does, it is a blind spot. */
    public fun expect(component: String) {
        require(validId(component)) { "Not a valid component ID: $component" }
        synchronized(lock) {
            expected.putIfAbsent(component, clock.wallMs())
            publishLocked()
        }
    }

    override fun report(component: String, health: PipelineHealth) {
        synchronized(lock) {
            val known = component in statusFlow.value
            if (!validId(component) || (!known && statusFlow.value.size >= HealthRegistry.MAX_COMPONENTS)) {
                dropped += 1
                return
            }
            if (health.state == SourceState.LIVE) {
                notLiveSince.remove(component)
            } else {
                notLiveSince.putIfAbsent(component, clock.wallMs())
            }
            statusFlow.value = statusFlow.value + (component to health)
            publishLocked()
        }
    }

    private fun publishLocked() {
        val statuses = statusFlow.value
        val spots = ArrayList<BlindSpot>()
        for ((component, since) in expected) {
            if (component !in statuses) spots += BlindSpot(component, REASON_NO_REPORT, sinceMs = since.coerceAtLeast(0))
        }
        for ((component, health) in statuses) {
            if (health.state == SourceState.LIVE) continue
            val since = notLiveSince[component] ?: clock.wallMs()
            spots += BlindSpot(component, health.reasonKey ?: REASON_NOT_LIVE, sinceMs = since.coerceAtLeast(0))
        }
        blindFlow.value = spots.sortedWith(compareBy<BlindSpot> { it.sinceMs }.thenBy { it.component })
    }

    private fun validId(component: String): Boolean =
        component.isNotBlank() && component.length <= HealthRegistry.MAX_COMPONENT_ID

    public companion object {
        /** The reason of an expected component that has not reported. */
        public const val REASON_NO_REPORT: String = "health_no_report"

        /** The reason of a component that is not live and gave no reason. */
        public const val REASON_NOT_LIVE: String = "health_not_live"
    }
}

/**
 * An in-memory [RecorderControl].
 *
 * [pin] keeps the recorder rules: a window without data in [dataSpans] gives
 * [PinResult.NO_DATA]; a window inside an existing pin gives [PinResult.ALREADY_PINNED]; a new pin
 * when [maxPins] pins exist gives [PinResult.PIN_QUOTA_FULL]; [failNextPin] gives
 * [PinResult.FAILED]. Only [PinResult.PINNED] changes the pins; overlapping and touching pins merge.
 *
 * [gaps] emits the kept gaps, oldest first, then each gap that [addGap] adds. It keeps the newest
 * [MAX_GAPS] gaps.
 */
public class FakeRecorderControl(public val maxPins: Int = DEFAULT_MAX_PINS) : RecorderControl {
    init {
        require(maxPins >= 1) { "maxPins must be 1 or more: $maxPins" }
    }

    private val lock = Any()
    private val pinList = ArrayList<TimeSpan>()
    private val gapList = MutableStateFlow<List<Pair<Long, MonitoringGap>>>(emptyList())
    private val usageFlow = MutableStateFlow<StorageUsage?>(null)
    private var nextGap = 1L
    private var failNext = false

    /** The time ranges that hold data. */
    @Volatile public var dataSpans: List<TimeSpan> = emptyList()

    override val storageUsage: StateFlow<StorageUsage?> = usageFlow.asStateFlow()

    /** The pins, by start time. */
    public val pins: List<TimeSpan>
        get() = synchronized(lock) { pinList.toList() }

    /** Sets the storage use. Null means the storage is not open yet. */
    public fun setStorageUsage(usage: StorageUsage?) {
        usageFlow.value = usage
    }

    /** Makes the next pin fail. */
    public fun failNextPin() {
        synchronized(lock) { failNext = true }
    }

    /** Adds [gap]. */
    public fun addGap(gap: MonitoringGap) {
        synchronized(lock) {
            val id = nextGap++
            gapList.value = (gapList.value + (id to gap)).takeLast(MAX_GAPS)
        }
    }

    override fun gaps(): Flow<MonitoringGap> = flow {
        var last = 0L
        gapList.collect { list ->
            for ((id, gap) in list) {
                if (id > last) {
                    last = id
                    emit(gap)
                }
            }
        }
    }

    override suspend fun pin(window: TimeSpan): PinResult = synchronized(lock) {
        if (failNext) {
            failNext = false
            return PinResult.FAILED
        }
        if (dataSpans.none { overlapsOrInside(it, window) }) return PinResult.NO_DATA
        if (pinList.any { it.startMs <= window.startMs && window.endMs <= it.endMs }) return PinResult.ALREADY_PINNED
        val touching = pinList.filter { it.startMs <= window.endMs && window.startMs <= it.endMs }
        if (touching.isEmpty() && pinList.size >= maxPins) return PinResult.PIN_QUOTA_FULL
        val start = (touching.map { it.startMs } + window.startMs).min()
        val end = (touching.map { it.endMs } + window.endMs).max()
        pinList.removeAll(touching.toSet())
        pinList.add(TimeSpan(start, end))
        pinList.sortBy { it.startMs }
        PinResult.PINNED
    }

    private fun overlapsOrInside(data: TimeSpan, window: TimeSpan): Boolean =
        if (window.durationMs == 0L) window.startMs in data else data.overlaps(window)

    public companion object {
        /** The default number of pins. */
        public const val DEFAULT_MAX_PINS: Int = 32

        /** The most gaps that the fake keeps. */
        public const val MAX_GAPS: Int = 1_000
    }
}
