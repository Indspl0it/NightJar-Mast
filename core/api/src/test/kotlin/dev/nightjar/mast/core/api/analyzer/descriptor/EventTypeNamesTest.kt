package dev.nightjar.mast.core.api.analyzer.descriptor

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerSamples.IDENTITY_REQUEST
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerSamples.replaced
import dev.nightjar.mast.core.api.event.EventType
import org.junit.Assert.assertThrows
import org.junit.Test

class EventTypeNamesTest {

    @Test
    fun `every event type has one unique name that maps back`() {
        assertThat(EventTypeNames.ALL).hasSize(EventType.entries.size)
        assertThat(EventTypeNames.ALL.toSet()).hasSize(EventType.entries.size)
        for (type in EventType.entries) {
            assertThat(EventTypeNames.typeOf(EventTypeNames.nameOf(type))).isEqualTo(type)
        }
    }

    @Test
    fun `names are the contract body names`() {
        assertThat(EventTypeNames.nameOf(EventType.IDENTITY_REQUESTED)).isEqualTo("IdentityRequested")
        assertThat(EventTypeNames.nameOf(EventType.SIDELINK_L2_ID)).isEqualTo("SidelinkL2Id")
        assertThat(EventTypeNames.nameOf(EventType.FAKE_BS_BLOCKED)).isEqualTo("FakeBsBlocked")
        assertThat(EventTypeNames.nameOf(EventType.GENERIC)).isEqualTo("GenericEvent")
    }

    @Test
    fun `lookups are exact and case-sensitive`() {
        for (bad in listOf("IdentityRequest", "identityRequested", "IDENTITY_REQUESTED", "Generic", "", " IdentityRequested")) {
            assertThat(EventTypeNames.typeOf(bad)).isNull()
        }
    }

    @Test
    fun `a misspelled consumes name is an error with its path`() {
        val yaml = replaced(
            IDENTITY_REQUEST,
            "consumes",
            "consumes: [IdentityRequested, SecurityModeObserverd, RegistrationState]",
        )
        val problems = assertThrows(AnalyzerDescriptorException::class.java) {
            AnalyzerDescriptorYaml.decode(yaml)
        }.problems
        assertThat(problems.map { it.path }).contains("consumes[1]")
        assertThat(problems.single { it.path == "consumes[1]" }.message).contains("SecurityModeObserverd")
    }

    @Test
    fun `consumed event types follow the consumes order`() {
        val d = AnalyzerSamples.identityRequest()
        assertThat(d.consumedEventTypes).containsExactly(
            EventType.IDENTITY_REQUESTED,
            EventType.SECURITY_MODE_OBSERVED,
            EventType.REGISTRATION_STATE,
        ).inOrder()
        assertThat(d.copy(consumes = listOf("IdentityRequested", "Nonsense")).consumedEventTypes)
            .containsExactly(EventType.IDENTITY_REQUESTED)
    }
}
