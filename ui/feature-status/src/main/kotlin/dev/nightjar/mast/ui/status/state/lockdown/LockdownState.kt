package dev.nightjar.mast.ui.status.state.lockdown

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.ui.design.component.kit.NjBanner
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.ui.clockTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.Optional
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/** When the active lockdown ends. */
sealed interface LockdownUntil {
    /** At a clock time. */
    data class At(val untilMs: Long) : LockdownUntil

    /** When the user leaves the place. */
    data object LeaveArea : LockdownUntil

    /** When the user stops it. */
    data object UserStops : LockdownUntil
}

/** The rules of the lockdown chip. */
object LockdownRules {
    /**
     * The end of the active lockdown, or null when no lockdown is active. A device-wide lockdown
     * wins over a SIM lockdown. With more than one SIM lockdown, the one that ends first shows.
     */
    fun until(state: ProtectionState?): LockdownUntil? {
        val active = state?.policies?.mapNotNull { policy -> policy.lockdown?.let { policy.sim to it } }.orEmpty()
        if (active.isEmpty()) return null
        val lockdown = active.firstOrNull { it.first.isDevice }?.second
            ?: active.minBy { it.second.untilMs ?: Long.MAX_VALUE }.second
        return when (lockdown.end) {
            LockdownEnd.ONE_HOUR -> lockdown.untilMs?.let { LockdownUntil.At(it) } ?: LockdownUntil.UserStops
            LockdownEnd.HERE -> LockdownUntil.LeaveArea
            LockdownEnd.UNTIL_STOPPED -> LockdownUntil.UserStops
        }
    }
}

/** The steps of the end-lockdown action. */
enum class EndStep { IDLE, ENDING, FAILED }

/**
 * The lockdown chip under the hero position: "Lockdown on · until 15:09" with "End lockdown". The
 * hero keeps its verdict. One tap on "End lockdown" ends the lockdown through the policy engine.
 * There is no confirm step: ending a lockdown puts the old level back, and the user can start the
 * lockdown again.
 */
class LockdownChipProvider(
    reader: ProtectionStateReader?,
    private val policy: PolicyEngineApi?,
    /**
     * Runs the end of the lockdown. It belongs to the provider (one per process), not to the
     * composition, so a rotation or leaving the screen does not cancel it midway.
     */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : StateSlotProvider {
    override val id: String = "lockdown"
    override val slot: StateSlotKey = StateSlotKey.STATUS_BANNER
    override val priority: Int = PRIORITY

    private val until: Flow<LockdownUntil?> = (reader?.state() ?: flowOf(null))
        .map { LockdownRules.until(it) }
        .catch { e ->
            if (e is CancellationException) throw e
            emit(null)
        }
        .distinctUntilChanged()
        .onEach { shown ->
            // No lockdown any more: a failed end must not show again on the next lockdown.
            if (shown == null) mutableStep.compareAndSet(EndStep.FAILED, EndStep.IDLE)
        }

    override val visible: Flow<Boolean> = until.map { it != null }

    private val mutableStep = MutableStateFlow(EndStep.IDLE)

    /**
     * The end step. It lives in the provider, so it is never saved as ENDING and restored without
     * a running end: after a process restart it starts again at IDLE.
     */
    val step: StateFlow<EndStep> = mutableStep.asStateFlow()

    /** "End lockdown" tapped, or "Try again" after a failure. One end runs at a time. */
    fun endLockdown() {
        if (!mutableStep.compareAndSet(EndStep.IDLE, EndStep.ENDING) &&
            !mutableStep.compareAndSet(EndStep.FAILED, EndStep.ENDING)
        ) {
            return
        }
        scope.launch {
            var done = false
            try {
                done = end()
            } finally {
                // Also when the provider scope is cancelled: never stay in ENDING.
                mutableStep.value = if (done) EndStep.IDLE else EndStep.FAILED
            }
        }
    }

    /** Ends the lockdown. Returns false when it failed or when no policy engine exists. */
    suspend fun end(): Boolean {
        val engine = policy ?: return false
        return try {
            engine.endLockdown()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    @Composable
    override fun Content() {
        val current by until.collectAsStateWithLifecycle(initialValue = null)
        val endStep by this.step.collectAsStateWithLifecycle()
        current?.let { shown ->
            LockdownChip(
                until = shown,
                zone = zone(),
                step = endStep,
                canEnd = policy != null,
                onEnd = ::endLockdown,
            )
        }
    }

    companion object {
        /** Below the modem banners, above no SIM and learning. */
        const val PRIORITY: Int = 400
    }
}

/** The chip card with its end button. */
@Composable
fun LockdownChip(
    until: LockdownUntil,
    zone: ZoneId,
    step: EndStep,
    canEnd: Boolean,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val untilText = when (until) {
        is LockdownUntil.At -> stringResource(R.string.state_lockdown_until_time, clockTime(LocalContext.current, until.untilMs, zone))
        LockdownUntil.LeaveArea -> stringResource(R.string.state_lockdown_until_area)
        LockdownUntil.UserStops -> stringResource(R.string.state_lockdown_until_stop)
    }
    val title = stringResource(R.string.state_lockdown_on, untilText)
    val ending = stringResource(R.string.state_lockdown_ending)
    val failed = stringResource(R.string.state_lockdown_failed)
    val end = stringResource(R.string.state_lockdown_end)
    val retry = stringResource(R.string.state_lockdown_retry)
    NjBanner(
        text = title,
        modifier = modifier.fillMaxWidth(),
        icon = "lock",
        sub = when (step) {
            EndStep.IDLE -> null
            EndStep.ENDING -> ending
            EndStep.FAILED -> failed
        },
        actionLabel = when {
            !canEnd -> null
            step == EndStep.IDLE -> end
            step == EndStep.FAILED -> retry
            else -> null
        },
        onAction = onEnd.takeIf { canEnd && step != EndStep.ENDING },
    )
}

@Module
@InstallIn(SingletonComponent::class)
object LockdownStateModule {
    /** One provider per process, so its restore step and running restore outlive the screen. */
    @Provides
    @Singleton
    fun provider(reader: Optional<ProtectionStateReader>, policy: Optional<PolicyEngineApi>): LockdownChipProvider =
        LockdownChipProvider(reader.orElse(null), policy.orElse(null))

    @Provides
    @IntoSet
    fun chip(provider: LockdownChipProvider): StateSlotProvider = provider
}

/** Declares the optional protection state and policy engine. */
@Module
@InstallIn(SingletonComponent::class)
interface LockdownStateInputs {
    @BindsOptionalOf
    fun protectionStateReader(): ProtectionStateReader

    @BindsOptionalOf
    fun policyEngine(): PolicyEngineApi
}
