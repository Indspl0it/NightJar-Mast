package dev.nightjar.mast.app.wiring.fakebs

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.readers.reads
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsHistory
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsListFeed
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsListState
import dev.nightjar.mast.oem.oplus.fakebs.HookStatus
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.radio.TableChanges
import java.util.Optional
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * The fake cell list of the OPLUS Health card, from the event store. It reads when it is collected
 * and again after each change of the events table, and whenever the state of the LSPosed module
 * changes (new reports can arrive only while the module is active). No timer runs.
 *
 * Each collection has its own [StoredFakeBsEventSource], so two collectors never share state. A new
 * LSPosed state starts a new source, which reads the history once more.
 *
 * @param events the event store.
 * @param changes the store change signal.
 * @param lsposedActive the LSPosed module state: true active, false not active, null not known.
 * @param io the context of the store reads.
 * @param nowMs the clock, in UTC epoch milliseconds.
 */
class StoredFakeBsListFeed(
    private val events: EventDao,
    private val changes: TableChanges,
    private val lsposedActive: Flow<Boolean?>,
    private val io: CoroutineContext,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : FakeBsListFeed {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun states(): Flow<FakeBsListState> = lsposedActive.distinctUntilChanged().flatMapLatest { active ->
        val history = FakeBsHistory(StoredFakeBsEventSource(events, io, nowMs), HookStatus { active })
        changes.reads(EVENT_TABLES) { history.list() }
    }

    companion object {
        /** The table that holds the events. */
        val EVENT_TABLES: Set<String> = setOf("events")

        /**
         * The LSPosed state of a hook module state. Only an active module counts as active. A module
         * that is absent is not active. A module that is starting or degraded is not known, so the
         * card never claims that new reports arrive.
         */
        fun lsposedOf(state: HookState): Boolean? = when (state) {
            HookState.ACTIVE -> true
            HookState.ABSENT -> false
            HookState.LOADING, HookState.DEGRADED -> null
        }
    }
}

/** Binds the fake cell list feed of the OPLUS Health card. */
@Module
@InstallIn(SingletonComponent::class)
object FakeBsWiringModule {
    @Provides
    @Singleton
    fun fakeBsListFeed(
        events: EventDao,
        changes: TableChanges,
        hook: Optional<HookPolicyChannel>,
        @IoDispatcher io: CoroutineDispatcher,
    ): FakeBsListFeed {
        val channel = hook.orElse(null)
        val lsposed: Flow<Boolean?> = channel?.state?.map { StoredFakeBsListFeed.lsposedOf(it) } ?: flowOf(false)
        return StoredFakeBsListFeed(events, changes, lsposed, io)
    }
}
