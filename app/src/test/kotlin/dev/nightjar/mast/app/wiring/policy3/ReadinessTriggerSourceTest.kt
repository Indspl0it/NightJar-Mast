package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ReadinessTriggerSourceTest {
    private suspend fun causes(vararg values: Boolean): List<TriggerCause> =
        ReadinessTriggerSource("part", flowOf(*values.toTypedArray())).triggers().toList().map { it.cause }

    @Test
    fun `a part that turns ready asks for one pass`() = runTest {
        assertThat(causes(false, true)).containsExactly(TriggerCause.CAPABILITY_CHANGED)
    }

    @Test
    fun `a part that is ready at the start asks for nothing`() = runTest {
        assertThat(causes(true, true)).isEmpty()
    }

    @Test
    fun `a part that goes away and comes back asks again and going away asks for nothing`() = runTest {
        assertThat(causes(true, false, true)).containsExactly(TriggerCause.CAPABILITY_CHANGED)
        assertThat(causes(false, true, false, true))
            .containsExactly(TriggerCause.CAPABILITY_CHANGED, TriggerCause.CAPABILITY_CHANGED)
    }
}
