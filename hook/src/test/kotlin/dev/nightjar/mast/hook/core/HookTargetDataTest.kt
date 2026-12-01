package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.PolicySnapshot
import org.junit.Test

class HookTargetDataTest {
    private fun snapshot(hookId: String, vararg params: Pair<String, String>) = PolicySnapshot(
        version = 1,
        hooks = listOf(
            PolicySnapshot.HookPolicy(
                hook_id = hookId,
                mode = PolicySnapshot.Mode.MODE_OBSERVE,
                params = params.map { PolicySnapshot.Param(it.first, it.second) },
            ),
        ),
    )

    @Test
    fun itemsOfThePluginEntryAreRead() {
        val data = HookTargetData("a_hook")

        data.apply(snapshot("a_hook", "handler" to "A#one| B#two ", "unsent" to "true"))

        assertThat(data.received).isTrue()
        assertThat(data.values("handler")).containsExactly("A#one", "B#two").inOrder()
        assertThat(data.first("handler")).isEqualTo("A#one")
        assertThat(data.flag("unsent")).isTrue()
        assertThat(data.values("missing")).isEmpty()
        assertThat(data.flag("missing")).isFalse()
    }

    @Test
    fun anEntryOfAnotherPluginIsIgnored() {
        val data = HookTargetData("a_hook")

        data.apply(snapshot("other_hook", "handler" to "A#one"))

        assertThat(data.received).isFalse()
        assertThat(data.values("handler")).isEmpty()
    }

    @Test
    fun aNewSnapshotReplacesTheItems() {
        val data = HookTargetData("a_hook")
        data.apply(snapshot("a_hook", "handler" to "A#one"))

        data.apply(snapshot("a_hook", "other" to "B#two"))

        assertThat(data.values("handler")).isEmpty()
        assertThat(data.values("other")).containsExactly("B#two")
    }

    @Test
    fun blankOverlongAndTooManyValuesAreDropped() {
        val many = (1..40).joinToString("|") { "C$it#m" }

        assertThat(HookTargetData.split("||  |")).isEmpty()
        assertThat(HookTargetData.split("x".repeat(HookTargetData.MAX_VALUE_CHARS + 1))).isEmpty()
        assertThat(HookTargetData.split(many)).hasSize(HookTargetData.MAX_VALUES)
    }

    @Test
    fun aTargetValueSplitsIntoClassAndMethod() {
        assertThat(HookTargetData.parseTarget("a.B#m")).isEqualTo("a.B" to "m")
        assertThat(HookTargetData.parseTarget("a.B")).isEqualTo("a.B" to null)
        assertThat(HookTargetData.parseTarget("a.B#")).isEqualTo("a.B" to null)
    }

    @Test
    fun joinAndSplitAreInverse() {
        val values = listOf("A#one", "B#two")

        assertThat(HookTargetData.split(HookTargetData.join(values))).isEqualTo(values)
    }
}
