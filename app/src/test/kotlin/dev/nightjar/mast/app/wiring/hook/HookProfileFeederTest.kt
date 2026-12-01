package dev.nightjar.mast.app.wiring.hook

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.registry.profile.OemValue
import kotlinx.coroutines.test.runTest
import org.junit.Test

class HookProfileFeederTest {
    private fun texts(vararg items: String) = OemValue.Texts(items.toList())

    private val group: Map<String, OemValue> = mapOf(
        "oplus_keylog" to texts("handler=a.B#one", "handler=c.D#two", "other=x", "bad entry", "=nothing", "empty="),
        "aosp_iradio_indication" to texts("not_sent=cellularIdentifierDisclosed", "not_sent=securityAlgorithmsUpdated"),
        "not_texts" to OemValue.Ids(mapOf("a" to 1L)),
    )

    // 1_001_000 is user 10: its app ID is 1000.
    private val uids = listOf(1000L, 1001L, 1001L, 1_001_000L)

    private fun build(g: Map<String, OemValue> = group, u: List<Long> = uids) = HookProfileParams.build(g, u)

    @Test
    fun valuesOfOneNameKeepTheirOrderAndAreJoined() {
        val params = build()

        assertThat(params["oplus_keylog"]).containsExactly("handler", "a.B#one|c.D#two", "other", "x")
        assertThat(params["aosp_iradio_indication"])
            .containsExactly("not_sent", "cellularIdentifierDisclosed|securityAlgorithmsUpdated")
    }

    @Test
    fun anItemThatIsNotATextListAndBadEntriesAreIgnored() {
        val params = build()

        assertThat(params).doesNotContainKey("not_texts")
        assertThat(params["oplus_keylog"]!!.keys).containsExactly("handler", "other")
    }

    @Test
    fun theRequestAuditHooksGetTheKnownAppIdsOfTheModemClients() {
        val params = build()

        // 1_001_000 is user 10: its app ID is 1000. The list has no duplicates and skips a client without a UID.
        assertThat(params["aosp_ril_caller"]).containsExactly("known_app_ids", "1000|1001")
        assertThat(params["aosp_ril_tunnel_caller"]).containsExactly("known_app_ids", "1000|1001")
    }

    @Test
    fun aProfileValueOfTheSameNameWinsOverTheDerivedList() {
        val params = build(mapOf("aosp_ril_caller" to texts("known_app_ids=1000")), listOf(1001L))

        assertThat(params["aosp_ril_caller"]).containsExactly("known_app_ids", "1000")
        assertThat(params["aosp_ril_tunnel_caller"]).containsExactly("known_app_ids", "1001")
    }

    @Test
    fun noProfileGivesNoParameters() {
        assertThat(HookProfileParams.of(null)).isEmpty()
    }

    @Test
    fun overlongOrSeparatorValuesAreDropped() {
        val params = build(mapOf("oplus_keylog" to texts("handler=" + "x".repeat(300), "handler=a|b", "handler=ok#m")), emptyList())

        assertThat(params["oplus_keylog"]).containsExactly("handler", "ok#m")
    }

    @Test
    fun theFeederPushesOnlyWhatDiffers() = runTest {
        val held = mutableMapOf<String, Map<String, String>>()
        val pushed = mutableListOf<String>()
        val feeder = HookProfileFeeder(
            params = { build() },
            current = { held[it] },
            push = { hookId, params ->
                pushed += hookId
                held[hookId] = params
                ControlResult.Done(readBack = null)
            },
        )

        val first = feeder.step()
        val second = feeder.step()

        assertThat(first).isEqualTo(4)
        assertThat(second).isEqualTo(0)
        assertThat(pushed).hasSize(4)
    }

    @Test
    fun aRefusedPushIsNotCountedAndIsTriedAgainNextTime() = runTest {
        var refuse = true
        val feeder = HookProfileFeeder(
            params = { build() },
            current = { null },
            push = { _, _ -> if (refuse) ControlResult.Failed("stale_version") else ControlResult.Done(readBack = null) },
        )

        assertThat(feeder.step()).isEqualTo(0)
        refuse = false
        assertThat(feeder.step()).isEqualTo(4)
    }

    @Test
    fun noHookProcessIsNotAFailure() = runTest {
        val feeder = HookProfileFeeder(params = { build() }, current = { null }, push = { _, _ -> ControlResult.Unsupported })

        assertThat(feeder.step()).isEqualTo(4)
    }
}
