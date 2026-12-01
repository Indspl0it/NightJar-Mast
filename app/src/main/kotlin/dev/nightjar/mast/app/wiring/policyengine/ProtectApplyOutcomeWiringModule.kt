package dev.nightjar.mast.app.wiring.policyengine

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.policy.reconcile.diff.PassOutcome
import dev.nightjar.mast.policy.reconcile.diff.UserPassOutcomes
import dev.nightjar.mast.ui.protect.home.vm.ApplyOutcome
import dev.nightjar.mast.ui.protect.home.vm.ProtectApplyOutcomeSource
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Gives the Protect screen what the reconcile pass of the last level change did: applied, not
 * applied, or waiting for a call to end. The reconciler reports each pass to [UserPassOutcomes].
 */
@Module
@InstallIn(SingletonComponent::class)
object ProtectApplyOutcomeWiringModule {

    @Provides
    @Singleton
    fun protectApplyOutcomeSource(outcomes: UserPassOutcomes): ProtectApplyOutcomeSource =
        object : ProtectApplyOutcomeSource {
            override val outcome: Flow<ApplyOutcome?> = outcomes.outcome.map { it?.let(::toUi) }
        }

    internal fun toUi(outcome: PassOutcome): ApplyOutcome = when (outcome) {
        PassOutcome.APPLIED -> ApplyOutcome.APPLIED
        PassOutcome.FAILED -> ApplyOutcome.FAILED
        PassOutcome.WAITING_FOR_CALL -> ApplyOutcome.WAITING_FOR_CALL
    }
}
