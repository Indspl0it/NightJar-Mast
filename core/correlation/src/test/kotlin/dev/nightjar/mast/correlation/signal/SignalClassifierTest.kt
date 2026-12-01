package dev.nightjar.mast.correlation.signal

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import org.junit.Test
import kotlin.test.assertFailsWith

class SignalClassifierTest {

    // Default mapping by raw severity.

    @Test
    fun `high severity without an override is strong by default`() {
        val result = classifier.classify(fakeBs())
        assertThat(result.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(result.mapping).isEqualTo(MappingStep(MappingSource.DEFAULT, SignalClass.STRONG, "severity:high"))
        assertThat(result.exclusion).isNull()
    }

    @Test
    fun `low severity without an override is medium by default`() {
        val result = classifier.classify(netTypeDrop())
        assertThat(result.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(result.mapping.source).isEqualTo(MappingSource.DEFAULT)
        assertThat(result.mapping.ref).isEqualTo("severity:low")
    }

    @Test
    fun `info severity without an override is weak by default`() {
        val result = classifier.classify(
            finding("network_type_drop", "drop_info", RawSeverity.INFO, TO_GERAN),
        )
        assertThat(result.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(result.mapping.source).isEqualTo(MappingSource.DEFAULT)
    }

    @Test
    fun `the class in the finding is not used, the descriptor decides`() {
        val result = classifier.classify(
            finding("network_type_drop", "drop_info", RawSeverity.INFO, TO_GERAN, signalClass = SignalClass.STRONG),
        )
        assertThat(result.signalClass).isEqualTo(SignalClass.WEAK)
    }

    // Overrides per reason.

    @Test
    fun `a cloned cell override is strong although the analyzer reports low`() {
        val result = classifier.classify(
            finding("cloned_cell", "clone_two_sites", RawSeverity.LOW, CLONED, version = 2),
        )
        assertThat(result.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(result.mapping).isEqualTo(
            MappingStep(MappingSource.OVERRIDE, SignalClass.STRONG, "analyzer:cloned_cell@2/reason:clone_two_sites"),
        )
    }

    @Test
    fun `a lonesome cell with no neighbours is weak although the analyzer reports high`() {
        val result = classifier.classify(
            finding("lonesome_cell", "no_neighbours", RawSeverity.HIGH, "cell.lonesome"),
        )
        assertThat(result.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(result.mapping.source).isEqualTo(MappingSource.OVERRIDE)
    }

    @Test
    fun `a redirect to 2G without protocol proof is medium, before security it is strong`() {
        val plain = classifier.classify(
            finding("redirect_downgrade", "redirect_to_2g", RawSeverity.HIGH, TO_GERAN),
        )
        val beforeSecurity = classifier.classify(redirect())
        assertThat(plain.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(plain.mapping.source).isEqualTo(MappingSource.OVERRIDE)
        assertThat(beforeSecurity.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(beforeSecurity.mapping.source).isEqualTo(MappingSource.DEFAULT)
    }

    @Test
    fun `the descriptor shorthand class applies to a reason without an entry`() {
        val result = classifier.classify(pagingRate())
        assertThat(result.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(result.mapping).isEqualTo(
            MappingStep(MappingSource.OVERRIDE, SignalClass.MEDIUM, "analyzer:paging_rate@1/shorthand"),
        )
        assertThat(result.exclusion).isNull()
    }

    @Test
    fun `when the finding severity and the entry severity differ the weaker default applies`() {
        // The entry says low (medium). The finding says high (strong). Medium applies.
        val result = classifier.classify(
            finding("network_type_drop", "net_type_drop", RawSeverity.HIGH, TO_GERAN),
        )
        assertThat(result.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(result.mapping.ref).isEqualTo("severity:high/descriptor_severity:low")
        assertThat(result.exclusion).isNull()
    }

    // Unknown never reads as evidence.

    @Test
    fun `a finding of an unknown analyzer is excluded and never strong`() {
        val result = classifier.classify(
            finding("no_such_analyzer", "anything", RawSeverity.HIGH, NULL_CIPHER, signalClass = SignalClass.STRONG),
        )
        assertThat(result.signalClass).isEqualTo(SignalClass.CORROBORATION)
        assertThat(result.exclusion).isEqualTo(Exclusion.UNKNOWN_ANALYZER)
        assertThat(result.mapping).isEqualTo(
            MappingStep(MappingSource.UNKNOWN, SignalClass.CORROBORATION, "analyzer:no_such_analyzer@1"),
        )
    }

    @Test
    fun `a finding of another analyzer version is excluded`() {
        val result = classifier.classify(
            finding("cloned_cell", "clone_two_sites", RawSeverity.LOW, CLONED, version = 1),
        )
        assertThat(result.exclusion).isEqualTo(Exclusion.UNKNOWN_ANALYZER)
        assertThat(result.signalClass).isEqualTo(SignalClass.CORROBORATION)
    }

    @Test
    fun `a lookup that returns the descriptor of another analyzer is not trusted`() {
        val wrong = SignalClassifier(DescriptorLookup { _, _ -> FAKE_BASE_STATION })
        val result = wrong.classify(redirect())
        assertThat(result.exclusion).isEqualTo(Exclusion.UNKNOWN_ANALYZER)
    }

    @Test
    fun `a reason without an entry and without a shorthand is excluded`() {
        val result = classifier.classify(
            finding("fake_base_station", "not_in_descriptor", RawSeverity.HIGH, FAKE_BS),
        )
        assertThat(result.exclusion).isEqualTo(Exclusion.UNKNOWN_REASON)
        assertThat(result.signalClass).isEqualTo(SignalClass.CORROBORATION)
        assertThat(result.mapping.ref).isEqualTo("analyzer:fake_base_station@1/reason:not_in_descriptor")
    }

    // Records.

    @Test
    fun `a classified finding must carry the class of its mapping step`() {
        assertFailsWith<IllegalArgumentException> {
            ClassifiedFinding(
                finding = fakeBs(),
                signalClass = SignalClass.STRONG,
                mapping = MappingStep(MappingSource.DEFAULT, SignalClass.WEAK, "severity:info"),
                exclusion = null,
            )
        }
    }

    @Test
    fun `a mapping step needs a reference`() {
        assertFailsWith<IllegalArgumentException> { MappingStep(MappingSource.RULE, SignalClass.STRONG, " ") }
    }

    @Test
    fun `the same finding always gets the same result`() {
        assertThat(classifier.classify(redirect())).isEqualTo(classifier.classify(redirect()))
    }
}
