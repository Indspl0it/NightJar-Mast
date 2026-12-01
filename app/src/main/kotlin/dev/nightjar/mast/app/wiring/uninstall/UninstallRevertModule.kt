package dev.nightjar.mast.app.wiring.uninstall

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.dal.api.model.CommandOutcome
import nightjar.contract.v1.JournalMirror
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the [ShellRevertMirror] to the bridge (`KIND_JOURNAL_SYNC`). The log upload device and the
 * A-GPS port wrap their root shell writes with it, so that the bridge can put those changes back
 * after the app is uninstalled.
 */
@Module
@InstallIn(SingletonComponent::class)
object UninstallRevertModule {
    @Provides
    @Singleton
    fun shellRevertMirror(commands: Provider<BridgeCommands>): ShellRevertMirror =
        ShellRevertMirror { entry ->
            checkJournalSync(commands.get().journalSync(JournalMirror(entries = listOf(entry))))
        }
}

/**
 * Turns the bridge answer to one journal sync of a single entry into a result. A success with an
 * empty payload means the bridge kept the entry. A success with a payload means the bridge kept
 * the other entries and skipped this one (the payload names the skipped targets), and every other
 * outcome means the sync was refused or failed. Both are thrown as [RevertNotKeptException], so
 * that [ShellRevertMirror] logs them.
 */
internal fun checkJournalSync(outcome: CommandOutcome) {
    when (outcome) {
        is CommandOutcome.Success ->
            if (outcome.payload.isNotEmpty()) throw RevertNotKeptException(SKIPPED_BY_BRIDGE)
        is CommandOutcome.Refused -> throw RevertNotKeptException(outcome.detail.ifBlank { "refused" })
        is CommandOutcome.Failed -> throw RevertNotKeptException(outcome.error.ifBlank { "failed" })
        CommandOutcome.Timeout -> throw RevertNotKeptException("timeout")
        CommandOutcome.Unsupported -> throw RevertNotKeptException("unsupported")
    }
}

private const val SKIPPED_BY_BRIDGE = "target_invalid"
