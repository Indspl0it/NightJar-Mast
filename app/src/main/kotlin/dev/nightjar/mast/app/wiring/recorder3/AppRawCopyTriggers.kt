package dev.nightjar.mast.app.wiring.recorder3

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.recorder.raw.RawCopyTriggers
import dev.nightjar.mast.store.api.EventDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/**
 * The outside events that wake a raw frame copy that waits.
 *
 * - A new bridge session: the bridge state is UP and its session number is new. The session that
 *   that is already up when the collection starts gives one element: one extra try, no harm.
 * - A commit of the events table: the DAO flow emits the newest event time when the collection
 *   starts and after each write. There is no timer.
 */
class AppRawCopyTriggers(
    private val bridgeHealth: () -> Flow<Pair<BridgeState, Long?>>,
    private val newestEventMs: () -> Flow<Long>,
) : RawCopyTriggers {

    constructor(client: BridgeClient, events: EventDao) : this(
        bridgeHealth = { client.health.map { it.state to it.sessionId } },
        newestEventMs = { events.observeLatest(1).map { rows -> rows.firstOrNull()?.tsMs ?: 0L } },
    )

    override fun bridgeSessions(): Flow<Unit> = bridgeHealth()
        .filter { it.first == BridgeState.UP }
        .map { it.second }
        .distinctUntilChanged()
        .map { }

    override fun eventCommits(): Flow<Long> = newestEventMs()
}
