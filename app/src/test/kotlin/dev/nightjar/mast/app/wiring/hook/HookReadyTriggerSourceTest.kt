package dev.nightjar.mast.app.wiring.hook

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class HookReadyTriggerSourceTest {
    private suspend fun causes(
        vararg states: Map<String, Boolean>,
        link: List<Boolean> = emptyList(),
    ): List<TriggerCause> =
        HookReadyTriggerSource(flowOf(*states), flowOf(*link.toTypedArray())).triggers().toList().map { it.cause }

    private fun ids(vararg id: String): Map<String, Boolean> = id.associateWith { true }

    @Test
    fun `the first hook that links starts one pass`() = runTest {
        assertThat(causes(emptyMap(), ids("supl"))).containsExactly(TriggerCause.HOOK_READY)
    }

    @Test
    fun `a new hook id starts a pass and an unchanged set does not`() = runTest {
        val out = causes(ids("supl"), ids("supl"), ids("supl", "xtra"))
        assertThat(out).containsExactly(TriggerCause.HOOK_READY, TriggerCause.HOOK_READY)
    }

    @Test
    fun `a hook that leaves starts nothing and its return starts a pass`() = runTest {
        val out = causes(ids("supl"), emptyMap(), ids("supl"))
        assertThat(out).containsExactly(TriggerCause.HOOK_READY, TriggerCause.HOOK_READY)
        assertThat(causes(ids("supl", "xtra"), ids("supl"))).containsExactly(TriggerCause.HOOK_READY)
    }

    @Test
    fun `a hook that was linked and turns healthy starts a pass`() = runTest {
        val out = causes(mapOf("supl" to false), mapOf("supl" to true))
        // The first value is a new id, the second turns it healthy.
        assertThat(out).containsExactly(TriggerCause.HOOK_READY, TriggerCause.HOOK_READY)
    }

    @Test
    fun `a health that turns bad starts nothing`() = runTest {
        val out = causes(mapOf("supl" to true), mapOf("supl" to false))
        assertThat(out).containsExactly(TriggerCause.HOOK_READY)
    }

    @Test
    fun `the link that turns active starts a pass and a link that stays active does not`() = runTest {
        assertThat(causes(link = listOf(false, true, true))).containsExactly(TriggerCause.HOOK_READY)
        assertThat(causes(link = listOf(true, false, true))).containsExactly(
            TriggerCause.HOOK_READY,
            TriggerCause.HOOK_READY,
        )
        assertThat(causes(link = listOf(false))).isEmpty()
    }
}
