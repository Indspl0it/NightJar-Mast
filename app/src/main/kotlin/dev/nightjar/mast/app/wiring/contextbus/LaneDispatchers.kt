package dev.nightjar.mast.app.wiring.contextbus

import kotlinx.coroutines.CoroutineDispatcher
import java.util.concurrent.ConcurrentHashMap

/**
 * Gives each lane of the event bus its own serial dispatcher on [base]: one dispatcher per SIM, so
 * the events of one SIM run in order and never wait for another SIM.
 *
 * At most [maxLanes] lanes get their own dispatcher. Lanes after that share one serial dispatcher.
 * The bus limits its lanes too, so the map never grows past [maxLanes].
 */
internal class LaneDispatchers(
    private val base: CoroutineDispatcher,
    private val maxLanes: Int,
) : (Int) -> CoroutineDispatcher {

    init {
        require(maxLanes >= 1) { "At least one lane" }
    }

    private val lanes = ConcurrentHashMap<Int, CoroutineDispatcher>()
    private val shared: CoroutineDispatcher = base.limitedParallelism(1)

    override fun invoke(laneKey: Int): CoroutineDispatcher {
        lanes[laneKey]?.let { return it }
        synchronized(lanes) {
            lanes[laneKey]?.let { return it }
            if (lanes.size >= maxLanes) return shared
            val dispatcher = base.limitedParallelism(1)
            lanes[laneKey] = dispatcher
            return dispatcher
        }
    }

    /** The lanes that have their own dispatcher. */
    val size: Int get() = lanes.size
}
