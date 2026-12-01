package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.runtime.RefusalCause as RuntimeCause
import dev.nightjar.mast.policy.reconcile.diff.RefusalCause
import org.junit.Test

class RefusalCauseMappingTest {
    @Test
    fun everyCauseOfTheRuntimeMapsToTheCauseOfTheSameName() {
        for (cause in RuntimeCause.entries) {
            assertThat(RuntimePlanExecutor.causeOf(cause).name).isEqualTo(cause.name)
        }
    }

    @Test
    fun bothListsHaveTheSameNamesAndTheSameStandingRule() {
        assertThat(RefusalCause.entries.map { it.name }).containsExactlyElementsIn(RuntimeCause.entries.map { it.name })
        for (cause in RuntimeCause.entries) {
            assertThat(RuntimePlanExecutor.causeOf(cause).standing).isEqualTo(cause.standing)
        }
    }
}
