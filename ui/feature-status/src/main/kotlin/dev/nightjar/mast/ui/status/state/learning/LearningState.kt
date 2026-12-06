package dev.nightjar.mast.ui.status.state.learning

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.kit.NjBanner
import dev.nightjar.mast.ui.status.R
import java.util.Optional
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * The learning progress of the area where the phone is now, for one SIM. An area is learned after
 * the phone was seen there on [of] calendar days. Another area has its own progress: the banner hides
 * in a learned area and shows again in an area that is not learned.
 *
 * @property day the number of days learned so far in this area, from 0.
 * @property of the number of calendar days an area needs, normally 3. The source gives the real value.
 */
data class SimLearning(val sim: SimSlot, val day: Int, val of: Int = LEARNING_DAYS) {
    init {
        require(!sim.isDevice) { "Learning belongs to one SIM." }
        require(day >= 0 && of > 0) { "Learning days cannot be negative: $day/$of" }
    }

    /** True while the baseline is still learning. */
    val learning: Boolean get() = day < of

    companion object {
        /** The calendar days that an area needs before its checks can flag anything. */
        const val LEARNING_DAYS: Int = 3
    }
}

/**
 * The learning progress of each SIM in the area where the phone is now. Without a binding the banner
 * stays hidden.
 */
interface LearningSource {
    /**
     * The progress of each SIM that has a known area. A SIM without a known area has no entry. Emits on
     * each change, also when the phone moves to another area.
     */
    fun learning(): Flow<List<SimLearning>>
}

/** What the learning banner says. */
sealed interface LearningBanner {
    /** One SIM is learning, for example a new SIM. */
    data class OneSim(val simNumber: Int, val day: Int, val of: Int) : LearningBanner

    /** Every SIM is learning, for example a new install. The day is the lowest of the SIMs. */
    data class AllSims(val day: Int, val of: Int) : LearningBanner
}

/** The rules of the learning banner. */
object LearningRules {
    /**
     * The banner for [sims], or null when no SIM is learning. After a SIM change only the new SIM
     * learns, so the banner names that SIM only.
     */
    fun banner(sims: List<SimLearning>): LearningBanner? {
        val learning = sims.filter { it.learning }.sortedBy { it.sim.index }
        if (learning.isEmpty()) return null
        if (learning.size >= 2 && learning.size == sims.size) {
            val slowest = learning.minBy { it.day }
            return LearningBanner.AllSims(slowest.day, slowest.of)
        }
        val first = learning.first()
        return LearningBanner.OneSim(first.sim.index + 1, first.day, first.of)
    }
}

/**
 * The neutral "Learning this area" banner on the Status screen. It is never a severity mark: while an
 * area learns, its checks cap at Info. It hides when the area is learned and shows again in an area
 * that is not learned.
 */
class LearningBannerProvider(source: LearningSource?) : StateSlotProvider {
    override val id: String = "learning"
    override val slot: StateSlotKey = StateSlotKey.STATUS_BANNER
    override val priority: Int = PRIORITY

    private val banner: Flow<LearningBanner?> = (source?.learning() ?: flowOf(emptyList()))
        .map { LearningRules.banner(it) }
        .catch { e ->
            if (e is CancellationException) throw e
            emit(null)
        }
        .distinctUntilChanged()

    override val visible: Flow<Boolean> = banner.map { it != null }

    @Composable
    override fun Content() {
        val current by banner.collectAsStateWithLifecycle(initialValue = null)
        current?.let { LearningBannerCard(it) }
    }

    companion object {
        /** Below every problem banner: learning is the calmest state. */
        const val PRIORITY: Int = 100
    }
}

/** The banner card. */
@Composable
fun LearningBannerCard(banner: LearningBanner, modifier: Modifier = Modifier) {
    val title = when (banner) {
        is LearningBanner.OneSim ->
            stringResource(R.string.state_learning_banner_sim, banner.simNumber, currentDay(banner.day, banner.of), banner.of)
        is LearningBanner.AllSims -> stringResource(R.string.state_learning_banner_all, currentDay(banner.day, banner.of), banner.of)
    }
    NjBanner(
        text = title,
        modifier = modifier.fillMaxWidth(),
        icon = "explore",
    )
}

@Module
@InstallIn(SingletonComponent::class)
object LearningStateModule {
    @Provides
    @IntoSet
    fun banner(source: Optional<LearningSource>): StateSlotProvider = LearningBannerProvider(source.orElse(null))
}

/** Declares the optional learning source. */
@Module
@InstallIn(SingletonComponent::class)
interface LearningStateInputs {
    @BindsOptionalOf
    fun learningSource(): LearningSource
}

/** The day of the learning period that runs now, counted from 1: 0 days learned is day 1. */
internal fun currentDay(daysLearned: Int, of: Int): Int = (daysLearned + 1).coerceIn(1, of)
