package dev.nightjar.mast.enforcement.safety

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The runtime has no path ban of its own: the one write ban, the IMEI, lives in the bridge writer,
 * which refuses the request. A plan for any path reaches the apply step.
 */
class SafetyChecksTest {

    @Test
    fun `the runtime applies a plan for a path that no profile lists`() = runTest {
        val (outcome, action) = runPlan("efs2:${Paths.NOT_LISTED}")

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(action.calls).contains("apply")
    }

    @Test
    fun `the runtime applies a plan for a path that a profile lists as read only`() = runTest {
        val (outcome, action) = runPlan("efs2:${Paths.READ_ONLY}")

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(action.calls).contains("apply")
    }

    private suspend fun runPlan(mechanism: String): Pair<TransactionOutcome, FakeAction> {
        val inner = FakeAction(FakeDevice())
        val rig = Rig()
        val request = EnforcementRequest(MechanismAction(inner, mechanism), inner.desired(), "policy")
        return rig.runtime.execute(request) to inner
    }
}
