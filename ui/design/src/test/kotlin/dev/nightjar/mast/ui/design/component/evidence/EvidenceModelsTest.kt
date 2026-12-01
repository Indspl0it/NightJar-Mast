package dev.nightjar.mast.ui.design.component.evidence

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Pure rules of the evidence rows: renderer choice, masking, bounds and the clock pattern. */
class EvidenceModelsTest {

    @Test
    fun anUnknownTypeFallsBackToTheKeyValueRenderer() {
        assertThat(rendererFor("paging_storm_v9", defaultEvidenceRenderers)).isSameInstanceAs(GenericKeyValueRenderer)
        assertThat(rendererFor("", defaultEvidenceRenderers)).isSameInstanceAs(GenericKeyValueRenderer)
        assertThat(rendererFor("   ", emptyMap())).isSameInstanceAs(GenericKeyValueRenderer)
    }

    @Test
    fun everyEvidenceTypeHasItsOwnRenderer() {
        val types = listOf(
            EvidenceEventTypes.RRC_RELEASE,
            EvidenceEventTypes.LOCATION_UPDATE,
            EvidenceEventTypes.IDENTITY_REQUEST,
            EvidenceEventTypes.IDENTITY_RESPONSE,
            EvidenceEventTypes.CIPHER_MODE_COMMAND,
            EvidenceEventTypes.POLICY_ACTION,
        )
        types.forEach { type ->
            assertThat(rendererFor(type, defaultEvidenceRenderers)).isNotSameInstanceAs(GenericKeyValueRenderer)
        }
        assertThat(defaultEvidenceRenderers.keys).containsExactlyElementsIn(types)
    }

    @Test
    fun theLookupTriesTheTrimmedLowerCaseType() {
        val rrc = defaultEvidenceRenderers.getValue(EvidenceEventTypes.RRC_RELEASE)
        assertThat(rendererFor(" RRC_Release ", defaultEvidenceRenderers)).isSameInstanceAs(rrc)
    }

    @Test
    fun aModuleRendererReplacesTheDefaultForTheSameType() {
        val custom = GenericKeyValueRenderer
        val joined = defaultEvidenceRenderers + (EvidenceEventTypes.RRC_RELEASE to custom)
        assertThat(rendererFor(EvidenceEventTypes.RRC_RELEASE, joined)).isSameInstanceAs(custom)
    }

    @Test
    fun identityKeysAreRecognized() {
        val identities = listOf(
            "imsi", "IMEI", "imeisv", "ue_imsi", "msisdn", "ICCID", "p-tmsi", "5g_guti", "suci", "supi",
            "identity", "mobile_identity", "phone number",
            "imsi_value", "imei_digits", "msisdn_e164", "msin", "ue_id", "ue_identity", "IMSI-Digits",
        )
        identities.forEach { assertThat(isIdentityKey(it)).isTrue() }
        val others = listOf("identity_type", "cause", "algorithm", "", "  ", "lac")
        others.forEach { assertThat(isIdentityKey(it)).isFalse() }
    }

    @Test
    fun masksKeepOnlyTheLastFourCharacters() {
        assertThat(maskIdentifier("001010000000001")).isEqualTo("***...0001")
        assertThat(maskIdentifier(" 1234 ")).isEqualTo("***...")
        assertThat(maskIdentifier("")).isEqualTo("***...")
        assertThat(maskIdentifier("12345")).isEqualTo("***...2345")
    }

    @Test
    fun keyValuePairsMaskIdentitiesAndMarkAbsentValues() {
        val pairs = evidencePairs(
            listOf(
                EvidenceField("imsi", "001010000000001"),
                EvidenceField("cause", null),
                EvidenceField("note", "   "),
                EvidenceField(" ", "dropped"),
                EvidenceField("identity_type", "IMSI"),
            ),
        )
        assertThat(pairs.pairs).containsExactly(
            EvidencePair("imsi", "***...0001"),
            EvidencePair("cause", null),
            EvidencePair("note", null),
            EvidencePair("identity_type", "IMSI"),
        ).inOrder()
        assertThat(pairs.hidden).isEqualTo(0)
    }

    @Test
    fun keyValuePairsAreBoundedAndTheRestCounted() {
        val fields = (1..MAX_EVIDENCE_FIELDS + 5).map { EvidenceField("k$it", "v$it") }
        val pairs = evidencePairs(fields)
        assertThat(pairs.pairs).hasSize(MAX_EVIDENCE_FIELDS)
        assertThat(pairs.hidden).isEqualTo(5)
        assertThat(evidencePairs(emptyList())).isEqualTo(EvidencePairs(emptyList(), 0))
    }

    @Test
    fun longTextIsCutWithAnEllipsis() {
        val long = "x".repeat(MAX_EVIDENCE_TEXT * 3)
        val cut = boundText(long)
        assertThat(cut).hasLength(MAX_EVIDENCE_TEXT)
        assertThat(cut).endsWith("…")
        assertThat(boundText("short")).isEqualTo("short")
        assertThat(safeText("  ")).isNull()
        assertThat(safeText(null)).isNull()
    }

    @Test
    fun identityLikeRunsAreMaskedWhateverTheKey() {
        assertThat(safeValue("data", "001010000000001")).isEqualTo("***...0001")
        assertThat(safeValue("payload", "imsi=001010000000001;tac=7")).isEqualTo("imsi=***...0001;tac=7")
        assertThat(safeValue("note", "TMSI 4F3A9C21 seen")).isEqualTo("TMSI ***...9C21 seen")
        assertThat(safeValue("note", "id 123456")).isEqualTo("id ***...3456")
        assertThat(maskSensitiveRuns("Identity response 001010000000001")).isEqualTo("Identity response ***...0001")
    }

    @Test
    fun shortNumbersAndPlainWordsStay() {
        assertThat(safeValue("cause", "12345")).isEqualTo("12345")
        assertThat(safeValue("arfcn", "62")).isEqualTo("62")
        assertThat(safeValue("note", "deadbee")).isEqualTo("deadbee")
        assertThat(safeValue("algorithm", "A5/1")).isEqualTo("A5/1")
        assertThat(safeValue("note", "Location Updating Request")).isEqualTo("Location Updating Request")
    }

    @Test
    fun maskingComesBeforeTheCutSoNoRunIsLeftHalfShown() {
        val text = "x".repeat(MAX_EVIDENCE_TEXT - 6) + "001010000000001"
        val shown = safeText(text)
        assertThat(shown).doesNotContain("00101")
        assertThat(checkNotNull(shown).length).isAtMost(MAX_EVIDENCE_TEXT)
    }

    @Test
    fun identityLikeRunsInKeysAreMasked() {
        val pairs = evidencePairs(listOf(EvidenceField("sub_001010000000001", "x")))
        assertThat(pairs.pairs.single().key).isEqualTo("sub_***...0001")
    }

    @Test
    fun fieldTextIgnoresCaseAndMasksIdentities() {
        val event = EvidenceEvent(
            type = EvidenceEventTypes.IDENTITY_RESPONSE,
            atMillis = 1L,
            fields = listOf(EvidenceField("Algorithm", " A5/1 "), EvidenceField("IMEI", "490154203237518")),
        )
        assertThat(event.fieldText(EvidenceFieldKeys.ALGORITHM)).isEqualTo("A5/1")
        assertThat(event.fieldText("imei")).isEqualTo("***...7518")
        assertThat(event.fieldText("absent")).isNull()
    }

    @Test
    fun millisecondsGoAfterTheSecondsField() {
        assertThat(clockPatternWithMillis("HH:mm:ss")).isEqualTo("HH:mm:ss.SSS")
        assertThat(clockPatternWithMillis("h:mm:ss a")).isEqualTo("h:mm:ss.SSS a")
        assertThat(clockPatternWithMillis("a h:mm:ss")).isEqualTo("a h:mm:ss.SSS")
        assertThat(clockPatternWithMillis("H:mm")).isEqualTo("H:mm")
        assertThat(clockPatternWithMillis("HH'h'mm'ss'")).isEqualTo("HH'h'mm'ss'")
        assertThat(clockPatternWithMillis("")).isEqualTo("")
    }
}
