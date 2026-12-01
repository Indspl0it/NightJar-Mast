package dev.nightjar.mast.research.unlock

import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.research.write.WriteGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads the conditions for a research write: research mode is on. It is the only
 * condition of a write. Every read is fresh, so a change of research mode shows at once.
 */
@Singleton
class WriteReadiness @Inject constructor(
    private val researchMode: ResearchModeStore,
) : WriteGate {
    /** The result of each condition now, in [UnlockCheck] order. */
    suspend fun evaluate(): List<CheckResult> = UnlockRules.evaluate(readInputs())

    override suspend fun isOpen(): Boolean = UnlockRules.canWrite(evaluate())

    /** The readings now. A source that throws gives null. */
    private suspend fun readInputs(): UnlockInputs =
        UnlockInputs(researchMode = guarded { researchMode.enabled.first() })

    private suspend fun <T> guarded(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}
