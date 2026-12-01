package dev.nightjar.mast.ui.health.state.storekey

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.health.R
import java.util.Optional
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** The result of one "start fresh". */
enum class StartFreshOutcome {
    /** All old data is gone and the app starts again now. */
    RESTARTING,

    /** App lock is on and the user did not authenticate. Nothing changed. */
    NOT_AUTHORIZED,

    /** No store key is lost (any more). Nothing changed. */
    NOT_NEEDED,

    /** Another removal runs. Nothing changed. */
    BUSY,

    /** The removal stopped on an error. */
    FAILED,
}

/**
 * "Start fresh" after NightJar lost the key of its stored data. The app binds it to the store.
 */
interface StoreStartFresh {
    /** True while the stored data cannot be read because its key is lost. Emits on each change. */
    val keyLost: Flow<Boolean>

    /**
     * Removes all NightJar data and NightJar's own keys. On [StartFreshOutcome.RESTARTING] the app
     * process ends and starts again with new keys.
     */
    suspend fun startFresh(): StartFreshOutcome
}

/** Where the "start fresh" card is. */
enum class StartFreshStep {
    /** The card offers "Start fresh". */
    READY,

    /** The removal runs, or the app starts again. */
    RUNNING,

    /** The user did not unlock NightJar. The card offers "Start fresh" again. */
    NOT_AUTHORIZED,

    /** The removal failed. The card offers "Start fresh" again. */
    FAILED,
}

/** The rules of the "start fresh" card. */
object StartFreshRules {
    /** The step after [outcome]. */
    fun after(outcome: StartFreshOutcome): StartFreshStep = when (outcome) {
        // The process ends now. Until then the card shows that the work runs.
        StartFreshOutcome.RESTARTING -> StartFreshStep.RUNNING
        StartFreshOutcome.NOT_AUTHORIZED -> StartFreshStep.NOT_AUTHORIZED
        // The card hides when the key is no longer lost. Another removal ends by itself.
        StartFreshOutcome.NOT_NEEDED, StartFreshOutcome.BUSY -> StartFreshStep.READY
        StartFreshOutcome.FAILED -> StartFreshStep.FAILED
    }
}

/**
 * The Health banner "Stored data cannot be read" with its one action, "Start fresh". It shows only
 * while a store key is lost. The removal runs in [scope], which lives as long as the process, so
 * leaving the screen does not stop it half way.
 */
class StoreKeyLostHealthBannerProvider(
    private val source: StoreStartFresh?,
    private val scope: CoroutineScope,
) : StateSlotProvider {
    override val id: String = "store_key_lost"
    override val slot: StateSlotKey = StateSlotKey.HEALTH_BANNER
    override val priority: Int = PRIORITY

    private val mutableStep = MutableStateFlow(StartFreshStep.READY)

    /** The step of the card. */
    val step: StateFlow<StartFreshStep> = mutableStep.asStateFlow()

    override val visible: Flow<Boolean> = (source?.keyLost ?: flowOf(false))
        .catch { e ->
            if (e is CancellationException) throw e
            emit(false)
        }
        .distinctUntilChanged()

    /**
     * Starts the removal. A tap while it runs does nothing. The move to [StartFreshStep.RUNNING] is
     * one compare-and-set, so two taps on two threads never start two removals.
     */
    fun startFresh() {
        val fresh = source ?: return
        if (!claimRun()) return
        scope.launch {
            val outcome = try {
                fresh.startFresh()
            } catch (e: CancellationException) {
                mutableStep.value = StartFreshStep.READY
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                StartFreshOutcome.FAILED
            }
            mutableStep.value = StartFreshRules.after(outcome)
        }
    }

    /** Moves the step to [StartFreshStep.RUNNING]. False when a removal already runs. */
    private fun claimRun(): Boolean {
        while (true) {
            val current = mutableStep.value
            if (current == StartFreshStep.RUNNING) return false
            if (mutableStep.compareAndSet(current, StartFreshStep.RUNNING)) return true
        }
    }

    @Composable
    override fun Content() {
        val current by step.collectAsStateWithLifecycle()
        StoreKeyLostHealthCard(step = current, onStartFresh = source?.let { { startFresh() } })
    }

    companion object {
        /** Above the no-root banner: without its stored data NightJar can show nothing. */
        const val PRIORITY: Int = 540
    }
}

/** The banner card. [onStartFresh] is null when no source is bound: the button then hides. */
@Composable
fun StoreKeyLostHealthCard(step: StartFreshStep, onStartFresh: (() -> Unit)?, modifier: Modifier = Modifier) {
    val spacing = NjMastTheme.spacing
    val sub = when (step) {
        StartFreshStep.READY -> R.string.state_storekey_health_sub
        StartFreshStep.RUNNING -> R.string.state_storekey_running
        StartFreshStep.NOT_AUTHORIZED -> R.string.state_storekey_not_authorized
        StartFreshStep.FAILED -> R.string.state_storekey_failed
    }
    NjCard(modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
            NjRow(
                title = stringResource(R.string.state_storekey_health_title),
                sub = stringResource(sub),
                lead = { NjSymbol(name = "history", contentDescription = null, color = NjMastTheme.colors.text2) },
            )
            NjRow(
                title = stringResource(R.string.state_storekey_limit_title),
                sub = stringResource(R.string.state_storekey_limit),
            )
            if (onStartFresh != null) {
                NjButton(
                    text = stringResource(R.string.state_storekey_start_fresh),
                    onClick = onStartFresh,
                    style = NjButtonStyle.Tonal,
                    enabled = step != StartFreshStep.RUNNING,
                    modifier = Modifier.padding(horizontal = spacing.m),
                )
            }
        }
    }
}

/** Adds the "start fresh" banner to the Health screen. */
@Module
@InstallIn(SingletonComponent::class)
object StoreKeyLostHealthModule {
    /**
     * One provider per process. The Health screen asks for the slot set each time it opens, so an
     * unscoped provider would show READY while an earlier removal still runs, and it would leak one
     * scope per visit. The one scope lives as long as the process.
     */
    @Provides
    @Singleton
    fun provider(
        source: Optional<StoreStartFresh>,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): StoreKeyLostHealthBannerProvider =
        StoreKeyLostHealthBannerProvider(source.orElse(null), CoroutineScope(SupervisorJob() + dispatcher))

    @Provides
    @IntoSet
    fun banner(provider: StoreKeyLostHealthBannerProvider): StateSlotProvider = provider
}

/** Declares the optional "start fresh" source of the Health screen. */
@Module
@InstallIn(SingletonComponent::class)
interface StoreKeyLostHealthInputs {
    @BindsOptionalOf
    fun storeStartFresh(): StoreStartFresh
}
