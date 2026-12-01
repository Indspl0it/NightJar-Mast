package dev.nightjar.mast.dal.registry.probe.checks

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.QdbStatus
import org.junit.Test

/**
 * The stored probe report: a round trip keeps every field, the stored text never holds an
 * identifier, and a damaged document reads as "no report", never as a good result.
 */
class ProbeReportJsonTest {

    private fun checks(status: CheckStatus = CheckStatus.SUPPORTED): List<CheckResult> =
        ProbeCheck.entries.map { CheckResult(it, status, "evidence for ${it.key}", 5) }

    private fun report(
        checks: List<CheckResult> = checks(),
        facts: ProbeFacts = ProbeFacts(
            profileId = "test-maker-tm1",
            socManufacturer = "QTI",
            boardPlatform = "testplatform",
            qrtrFound = listOf(21L, 36L, 4097L),
            qrtrMissing = listOf(100L),
            extBuildId = ProbeFixtures.BUILD_ID,
            otaLogMode = OtaLogMode.ENCRYPTED,
            qdbStatus = QdbStatus.EXTRACTABLE,
            radioInterfaceVersion = "3.0",
            radioApis = mapOf("a" to ApiResult.WORKS, "b" to ApiResult.FAILED),
            simSlots = 2,
            simPresent = 1,
        ),
    ): ProbeReport = ProbeReport(
        startedAtMs = 1_000L,
        durationMs = 4_200L,
        checks = checks,
        facts = facts,
        limits = ProbeLimit.from(checks),
        commandsSent = listOf("verno", "apply_mask_set", "restore_masks"),
        commandsDropped = 0,
        commandsRefused = 0,
    )

    @Test
    fun roundTripKeepsEveryField() {
        val original = report()
        val decoded = ProbeReportJson.decode(ProbeReportJson.encode(original))
        assertThat(decoded).isEqualTo(original)
    }

    @Test
    fun roundTripKeepsNullFacts() {
        val original = report(checks = checks(CheckStatus.UNKNOWN), facts = ProbeFacts())
        val decoded = ProbeReportJson.decode(ProbeReportJson.encode(original))
        assertThat(decoded).isEqualTo(original)
        assertThat(decoded?.limits).contains(ProbeLimit.UNVERIFIED_CHECKS)
    }

    @Test
    fun encodeMasksIdentifiersInEveryText() {
        val imsi = "001010000000001"
        val leaky = report(
            checks = ProbeCheck.entries.map { CheckResult(it, CheckStatus.SUPPORTED, "seen $imsi", 1) },
            facts = ProbeFacts(extBuildId = "BUILD-$imsi", boardPlatform = "line\nbreak \"quoted\""),
        )
        val json = ProbeReportJson.encode(leaky)
        assertThat(json).doesNotContain(imsi)
        assertThat(json).contains("***...0001")
        // Control characters never reach the stored text, and quotes are escaped.
        assertThat(json).doesNotContain("\n")
        assertThat(json).contains("\\\"quoted\\\"")
        assertThat(ProbeReportJson.decode(json)).isNotNull()
    }

    @Test
    fun damagedDocumentsDecodeToNull() {
        val good = ProbeReportJson.encode(report())
        val damaged = listOf(
            "",
            "not json",
            "[]",
            good.dropLast(1),
            good.replace("\"format\":1", "\"format\":2"),
            good.replace("\"durationMs\":4200", "\"durationMs\":-1"),
            good.replace("\"durationMs\":4200", "\"durationMs\":\"4200\""),
            good.replace("\"simPresent\":1", "\"simPresent\":3"),
            good.replace("\"checks\":[", "\"checks\":[1,"),
        )
        for (text in damaged) assertThat(ProbeReportJson.decode(text)).isNull()
    }

    @Test
    fun missingOrUnknownChecksReadAsUnknown() {
        val good = ProbeReportJson.encode(report())
        val withoutRoot = good.replace(
            "{\"check\":\"root\",\"status\":\"supported\",\"evidence\":\"evidence for root\",\"elapsedMs\":5},",
            "{\"check\":\"future_check\",\"status\":\"supported\",\"evidence\":\"x\",\"elapsedMs\":5},",
        )
        assertThat(withoutRoot).isNotEqualTo(good)
        val decoded = ProbeReportJson.decode(withoutRoot)
        assertThat(decoded?.status(ProbeCheck.ROOT)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(decoded?.limits).containsAtLeast(ProbeLimit.NO_ROOT, ProbeLimit.UNVERIFIED_CHECKS)
    }

    @Test
    fun unknownStatusReadsAsUnknown() {
        val text = ProbeReportJson.encode(report()).replaceFirst("\"status\":\"supported\"", "\"status\":\"great\"")
        assertThat(ProbeReportJson.decode(text)?.status(ProbeCheck.ROOT)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun duplicateCheckIsRefused() {
        val good = ProbeReportJson.encode(report())
        val rootEntry =
            "{\"check\":\"root\",\"status\":\"supported\",\"evidence\":\"evidence for root\",\"elapsedMs\":5}"
        val doubled = good.replace(rootEntry, "$rootEntry,$rootEntry")
        assertThat(ProbeReportJson.decode(doubled)).isNull()
    }

    @Test
    fun storedLimitsCannotHideADerivedLimit() {
        val unknownRoot = checks().map {
            if (it.check == ProbeCheck.ROOT) it.copy(status = CheckStatus.UNKNOWN) else it
        }
        val text = ProbeReportJson.encode(report(checks = unknownRoot))
            .replace(Regex("\"limits\":\\[[^\\]]*\\]"), "\"limits\":[]")
        val decoded = ProbeReportJson.decode(text)
        assertThat(decoded?.limits)
            .containsAtLeast(ProbeLimit.NETWORK_SIDE, ProbeLimit.NO_ROOT, ProbeLimit.UNVERIFIED_CHECKS)
    }

    @Test
    fun decodeDropsRadioApiNamesThatBreakTheNameRule() {
        val text = ProbeReportJson.encode(report()).replace(
            "\"radioApis\":{\"a\":\"works\",\"b\":\"failed\"}",
            "\"radioApis\":{\"ok_name\":\"works\",\"bad name!\":\"works\",\"id001010000000001\":\"works\"}",
        )
        assertThat(text).contains("bad name!")
        val decoded = ProbeReportJson.decode(text)
        assertThat(decoded?.facts?.radioApis).containsExactly("ok_name", ApiResult.WORKS)
    }

    @Test
    fun encodeLeavesOutRadioApiNamesThatBreakTheNameRule() {
        val facts = ProbeFacts(radioApis = mapOf("ok_name" to ApiResult.WORKS, "id001010000000001" to ApiResult.WORKS))
        val json = ProbeReportJson.encode(report(facts = facts))
        assertThat(json).doesNotContain("001010000000001")
        assertThat(ProbeReportJson.decode(json)?.facts?.radioApis).containsExactly("ok_name", ApiResult.WORKS)
    }

    @Test
    fun stringEscapesEveryControlCharacter() {
        assertThat(ProbeReportJson.str("a\u0001b")).isEqualTo("\"a\\u0001b\"")
        assertThat(ProbeReportJson.str("tab\there")).isEqualTo("\"tab\\there\"")
        assertThat(ProbeReportJson.str("back\\slash")).isEqualTo("\"back\\\\slash\"")
    }

    @Test
    fun probeReportRequiresOneResultPerCheckInOrder() {
        val missing = runCatching { report(checks = checks().drop(1)) }
        assertThat(missing.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        val reversed = runCatching { report(checks = checks().reversed()) }
        assertThat(reversed.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
    }
}
