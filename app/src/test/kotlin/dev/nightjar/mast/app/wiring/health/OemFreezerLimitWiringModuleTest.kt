package dev.nightjar.mast.app.wiring.health

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.hook.HookProfileParams
import dev.nightjar.mast.dal.registry.profile.OemValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.PipelineHealth
import org.junit.Test

class OemFreezerLimitWiringModuleTest {
    private val ok = PipelineHealth(state = PipelineHealth.State.STATE_OK)
    private val down = PipelineHealth(state = PipelineHealth.State.STATE_DOWN)

    /** The hook parameters of a profile with a freezer hook, as the reference profile gives them. */
    private val withFreezer = HookProfileParams.build(
        mapOf(
            "freezer_exempt" to OemValue.Texts(listOf("freezer=hans")),
            "keylog" to OemValue.Texts(listOf("handler=a.B#m")),
        ),
        emptyList(),
    )

    @Test
    fun `only a hook item with the freezer parameter marks a freezer`() {
        assertThat(OemFreezerLimitWiringModule.freezerHooksOf(withFreezer)).containsExactly("freezer_exempt")
        assertThat(OemFreezerLimitWiringModule.freezerHooksOf(HookProfileParams.of(null))).isEmpty()
    }

    @Test
    fun `a phone with a freezer and no installed hook has the limit until the hook reports OK`() = runTest {
        val statuses = MutableStateFlow<Map<String, PipelineHealth>>(emptyMap())
        val freezerHooks = flowOf(OemFreezerLimitWiringModule.freezerHooksOf(withFreezer))

        OemFreezerLimitWiringModule.freezerLimit(freezerHooks, statuses).test {
            // No LSPosed: no hook reports.
            assertThat(awaitItem()).isTrue()
            // A hook that is not linked, unresolved or switched off reports no OK: still the limit.
            statuses.value = mapOf("freezer_exempt" to down, "keylog" to ok)
            expectNoEvents()
            // The hook is installed: no line.
            statuses.value = mapOf("freezer_exempt" to ok)
            assertThat(awaitItem()).isFalse()
            statuses.value = emptyMap()
            assertThat(awaitItem()).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a phone whose profile has no freezer item never has the limit`() = runTest {
        val noFreezer = HookProfileParams.build(mapOf("keylog" to OemValue.Texts(listOf("handler=a.B#m"))), emptyList())

        OemFreezerLimitWiringModule.freezerLimit(
            flowOf(OemFreezerLimitWiringModule.freezerHooksOf(noFreezer)),
            flowOf(emptyMap()),
        ).test {
            assertThat(awaitItem()).isFalse()
            awaitComplete()
        }
    }
}
