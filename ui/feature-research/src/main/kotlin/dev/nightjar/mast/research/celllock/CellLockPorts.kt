package dev.nightjar.mast.research.celllock

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import kotlinx.coroutines.flow.Flow

/**
 * Sends a cell and band lock to the OEM radio service. The app binds it on top of the OEM module.
 *
 * A lock is a research write: no restore, no automatic revert, not listed in Restore everything.
 * One lock or removal is one journal transaction with the trigger "research". The OEM radio
 * service has no call that reads the lock back, so a lock that the modem accepts comes back as
 * [ResearchWriteOutcome.Applied] with no read-back. A change is sent even during a call: it is
 * the user's own research command and it does not run through the enforcement apply path.
 */
interface CellBandLockPort {
    /**
     * True while the lock is available: the OEM radio service answers on this phone. A phone
     * without the service, or without the LSPosed module, gives false.
     */
    val lockAvailable: Flow<Boolean>

    /** Locks the SIM of [request] to its cell and band. Never throws for bad input. */
    suspend fun lock(request: CellLockRequest): ResearchWriteOutcome

    /**
     * Removes the lock of [netType] on SIM slot [sim]. A removal does not need [lockAvailable]: the
     * user must always be able to take a lock off.
     */
    suspend fun unlock(sim: Int, netType: LockNetType): ResearchWriteOutcome
}

/** The cell lock port. Without a binding, the tool says that the lock is not available. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class CellLockModule {
    @BindsOptionalOf
    abstract fun port(): CellBandLockPort
}
