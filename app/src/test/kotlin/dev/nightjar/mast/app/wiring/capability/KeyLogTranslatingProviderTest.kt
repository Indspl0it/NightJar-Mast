package dev.nightjar.mast.app.wiring.capability

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import dev.nightjar.mast.dal.registry.profile.OemValue
import dev.nightjar.mast.hook.plugins.oplus.keylog.KeyLogRecord
import dev.nightjar.mast.hook.plugins.oplus.keylog.KeyLogTranslator
import dev.nightjar.mast.oem.oplus.keylog.KeyLogEventTranslator
import dev.nightjar.mast.oem.oplus.keylog.KeyLogPayload
import dev.nightjar.mast.oem.oplus.keylog.KeyLogTypes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PagingObserved
import nightjar.contract.v1.Source
import org.junit.Test

class KeyLogTranslatingProviderTest {
    /** A provider that replays [scripted] once per collection and counts the other calls. */
    private class ScriptedProvider(private val scripted: List<NormalizedEvent>) : ObservationProvider {
        var stops = 0
        override val meta: PluginMeta = PluginMeta("hook_events", 1, 1..1, emptySet(), emptySet())
        override val backendId: String = "hook"
        override val health: StateFlow<ProviderHealth> = MutableStateFlow(ProviderHealth.STOPPED)

        override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> = emptyMap()

        override suspend fun start(config: ObservationConfig) = Unit

        override suspend fun stop() {
            stops++
        }

        override fun events(): Flow<NormalizedEvent> = scripted.asFlow()
    }

    private val profileTypes = KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 70L, "frequent_paging" to 141L))

    // The hook output is the real input: the raw events of the hook translator.
    private fun hookRaw(type: Int, errcode: Int, seq: Long) =
        KeyLogTranslator.toRawEvent(KeyLogRecord(type, packedSlotAndNetworkType = 13, errcode = errcode, isMessage = 0), 1, seq, 9L)

    private val other = NormalizedEvent(seq = 2, source = Source.SOURCE_FW, backend = "hook")

    @Test
    fun hookRawPayloadsBecomeEventsWithTheProfileTypeNumbers() = runTest {
        val delegate = ScriptedProvider(listOf(hookRaw(70, 975, 1), other, hookRaw(141, 4, 3), hookRaw(19, 0, 4)))
        val provider = KeyLogTranslatingProvider(delegate) { KeyLogEventTranslator(profileTypes) }

        val events = provider.events().toList()

        assertThat(events).hasSize(3)
        assertThat(events[0].fake_bs_blocked!!.arfcn).isEqualTo(975)
        assertThat(events[0].sim).isEqualTo(1)
        assertThat(events[1]).isEqualTo(other)
        assertThat(events[2].paging_observed!!.no_dds).isTrue()
        assertThat(events[2].paging_observed!!.followed_by).isEqualTo(PagingObserved.FollowedBy.FOLLOWED_BY_NONE)
        assertThat(provider.keyLogTranslator.unknownTypeCount).isEqualTo(1L)
    }

    @Test
    fun swappedProfileNumbersSwapTheMeaning() = runTest {
        val swapped = KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 141L, "frequent_paging" to 70L))
        val provider = KeyLogTranslatingProvider(ScriptedProvider(listOf(hookRaw(141, 975, 1)))) { KeyLogEventTranslator(swapped) }

        assertThat(provider.events().toList().single().fake_bs_blocked!!.arfcn).isEqualTo(975)
    }

    @Test
    fun withoutTheOplusExtensionEveryKeyLogMessageIsDroppedAndOtherEventsPass() = runTest {
        val provider = KeyLogTranslatingProvider(ScriptedProvider(listOf(hookRaw(70, 975, 1), other))) {
            KeyLogEventTranslator(KeyLogTranslatingProvider.keyLogTypesOf(null, null))
        }

        assertThat(provider.events().toList()).containsExactly(other)
    }

    @Test
    fun aTranslatorThatCannotBeBuiltDropsKeyLogMessagesOnly() = runTest {
        val provider = KeyLogTranslatingProvider(ScriptedProvider(listOf(hookRaw(70, 975, 1), other))) {
            throw IllegalStateException("profile unreadable")
        }

        assertThat(provider.events().toList()).containsExactly(other)
    }

    @Test
    fun theTranslatorIsBuiltOnceForEveryCollection() = runTest {
        var builds = 0
        val provider = KeyLogTranslatingProvider(ScriptedProvider(listOf(hookRaw(70, 975, 1)))) {
            builds++
            KeyLogEventTranslator(profileTypes)
        }

        provider.events().toList()
        provider.events().toList()

        assertThat(builds).isEqualTo(1)
    }

    @Test
    fun otherCallsGoToTheDelegate() = runTest {
        val delegate = ScriptedProvider(emptyList())
        val provider = KeyLogTranslatingProvider(delegate) { KeyLogEventTranslator(profileTypes) }

        provider.stop()

        assertThat(delegate.stops).isEqualTo(1)
        assertThat(provider.meta).isEqualTo(delegate.meta)
        assertThat(provider.backendId).isEqualTo("hook")
    }

    @Test
    fun theHookFieldNamesMatchTheAppPayloadReader() {
        assertThat(KeyLogTranslator.RAW_EVENT_TYPE).isEqualTo(KeyLogPayload.EVENT_TYPE)
        assertThat(KeyLogTranslator.FIELD_TYPE).isEqualTo(KeyLogPayload.FIELD_TYPE)
        assertThat(KeyLogTranslator.FIELD_ERRCODE).isEqualTo(KeyLogPayload.FIELD_ERRCODE)
        assertThat(KeyLogTranslator.FIELD_PACKED).isEqualTo(KeyLogPayload.FIELD_PACKED)
        assertThat(KeyLogTranslator.FIELD_IS_MESSAGE).isEqualTo(KeyLogPayload.FIELD_IS_MESSAGE)
        val payload = KeyLogPayload.fromEvent(hookRaw(141, 4, 7))!!
        assertThat(payload.type).isEqualTo(141)
        assertThat(payload.errcode).isEqualTo(4)
        assertThat(payload.packedSlotAndNetworkType).isEqualTo(13)
        assertThat(payload.isMessage).isEqualTo(0)
        assertThat(payload.sim).isEqualTo(1)
    }

    @Test
    fun keyLogTypesComeOnlyFromAnOplusProfileWithAnIdMap() {
        val ids = OemValue.Ids(mapOf("fake_bs_blocked" to 70L, "frequent_paging" to 141L))
        val oem = mapOf("oplus" to mapOf("keylog_types" to ids))

        assertThat(KeyLogTranslatingProvider.keyLogTypesOf("oplus", oem)).isEqualTo(KeyLogTypes(70, 141))
        assertThat(KeyLogTranslatingProvider.keyLogTypesOf("other", oem)).isEqualTo(KeyLogTypes.NONE)
        assertThat(KeyLogTranslatingProvider.keyLogTypesOf(null, oem)).isEqualTo(KeyLogTypes.NONE)
        assertThat(KeyLogTranslatingProvider.keyLogTypesOf("oplus", null)).isEqualTo(KeyLogTypes.NONE)
        assertThat(KeyLogTranslatingProvider.keyLogTypesOf("oplus", emptyMap())).isEqualTo(KeyLogTypes.NONE)
        val texts = mapOf("oplus" to mapOf("keylog_types" to OemValue.Texts(listOf("70"))))
        assertThat(KeyLogTranslatingProvider.keyLogTypesOf("oplus", texts)).isEqualTo(KeyLogTypes.NONE)
    }
}
