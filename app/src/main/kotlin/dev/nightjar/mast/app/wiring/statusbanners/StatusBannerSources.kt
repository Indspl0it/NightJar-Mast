package dev.nightjar.mast.app.wiring.statusbanners

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.baseline.BaselinesConfigReader
import dev.nightjar.mast.app.wiring.baseline.SimSlotHashes
import dev.nightjar.mast.app.wiring.readers.ReadTables
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.ui.status.state.learning.LearningSource
import dev.nightjar.mast.ui.status.state.learning.SimLearning
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.flow.merge

/**
 * The learning state of the baselines of one SIM.
 *
 * @property days the most days of data that one baseline of the SIM holds.
 * @property learning true while no baseline of the SIM is ready.
 */
data class SimBaselineProgress(val days: Int, val learning: Boolean)

/**
 * The learning banner source, from the baseline engine.
 *
 * - The SIMs are the slots with a known SIM (the hashed serial number of the SIM rows). Before the
 *   SIM rows are read, the list is empty and the banner stays hidden.
 * - A SIM learns while none of its baselines is ready, the same rule that caps its findings. Its
 *   day is the most days of data that one of its baselines holds, below [learningDays]. A SIM with
 *   no baseline yet is on day 0. The learning period is read from the baselines config once.
 * - The list is read again at each change of the SIM rows, at each change of the stored baselines
 *   (the store tells the app) and at each [refreshOn] event, on [io]. No timer runs.
 *
 * @param progressOf the progress of the SIM with the given hash, or null when it cannot be read.
 *   Such a SIM is left out, so an unknown state never shows as learning.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BaselineLearningSource(
    private val slots: Flow<Map<Int, String>?>,
    private val progressOf: (String) -> SimBaselineProgress?,
    learningDays: () -> Int,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val changes: TableChanges,
    private val refreshOn: Flow<Unit> = emptyFlow(),
) : LearningSource {

    // Read once, on the first collection, off the main thread.
    private val days: Int by lazy { learningDays().coerceAtLeast(1) }

    override fun learning(): Flow<List<SimLearning>> = slots.flatMapLatest { map ->
        merge(changes.observe(ReadTables.BASELINES), refreshOn).map { learningOf(map) }
    }.distinctUntilChanged().flowOn(io)

    internal fun learningOf(map: Map<Int, String>?): List<SimLearning> {
        if (map == null) return emptyList()
        val learningDays = days
        return map.entries.sortedBy { it.key }.mapNotNull { (slot, hash) ->
            if (slot < 0) return@mapNotNull null
            val progress = progressOf(hash) ?: return@mapNotNull null
            val day = if (progress.learning) progress.days.coerceIn(0, learningDays - 1) else learningDays
            SimLearning(sim = SimSlot(slot), day = day, of = learningDays)
        }
    }

    companion object {
    }
}

/** Binds the learning banner source of the Status screen. */
@Module
@InstallIn(SingletonComponent::class)
object StatusBannerSourcesModule {
    private const val TAG = "NightJarBanners"

    @Provides
    @Singleton
    fun learningSource(
        @ApplicationContext context: Context,
        stats: Provider<BaselineStats>,
        hashes: SimSlotHashes,
        changes: TableChanges,
        resume: ResumeSignal,
    ): LearningSource = BaselineLearningSource(
        slots = hashes.slots,
        progressOf = { hash -> progressOf(stats.get(), hash) },
        learningDays = { learningDays(context) },
        changes = changes,
        refreshOn = resume.generation.map { },
    )

    /** The progress of the SIM with [hash], or null when the engine cannot answer. */
    internal fun progressOf(stats: BaselineStats, hash: String): SimBaselineProgress? = try {
        val views = stats.keys().filter { it.isForSim(hash) }.map { stats.baseline(it) }
        if (views.isEmpty()) {
            SimBaselineProgress(days = 0, learning = true)
        } else {
            SimBaselineProgress(days = views.maxOf { it.daysOfData }, learning = views.none { !it.learning })
        }
    } catch (e: RuntimeException) {
        NjLog.w(TAG, "The baseline progress could not be read.", e)
        null
    }

    /** The learning days of the baselines config file, or the engine default when it cannot be read. */
    private fun learningDays(context: Context): Int {
        val text = try {
            context.assets.open(BaselinesConfigReader.ASSET).use { it.readBytes().decodeToString() }
        } catch (_: Exception) {
            // A missing file keeps the engine default, as the engine itself does.
            ""
        }
        return BaselinesConfigReader.parse(text).config.learningDays
    }
}
