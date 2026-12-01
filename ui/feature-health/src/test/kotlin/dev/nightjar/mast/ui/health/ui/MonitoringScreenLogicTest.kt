package dev.nightjar.mast.ui.health.ui

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.health.MonitoringFixtures
import dev.nightjar.mast.ui.health.R
import dev.nightjar.mast.ui.health.detail.restartMarks
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallUi
import dev.nightjar.mast.ui.health.vm.CapabilitySourceKind
import dev.nightjar.mast.ui.health.vm.CoverageDayUi
import dev.nightjar.mast.ui.health.vm.BlindCause
import dev.nightjar.mast.ui.health.vm.CoverageKind
import dev.nightjar.mast.ui.health.vm.CoverageSpanUi
import dev.nightjar.mast.ui.health.vm.HealthHeadline
import dev.nightjar.mast.ui.health.vm.HealthUiState
import dev.nightjar.mast.ui.health.vm.PartUi
import dev.nightjar.mast.ui.health.vm.RestartUi
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Test

class MonitoringScreenLogicTest {
    private val fixtures = MonitoringFixtures

    // ---- Header ----

    @Test
    fun `only live is calm and only a proved problem is the severity mark`() {
        assertThat(headerTone(fixtures.LIVE)).isEqualTo(NjBadgeTone.Ok)
        assertThat(headerTone(fixtures.LIMITED)).isEqualTo(NjBadgeTone.Mid)
        assertThat(headerTone(fixtures.NOT_WATCHING_NO_ROOT)).isEqualTo(NjBadgeTone.Mid)
    }

    @Test
    fun `a bridge that nobody broke is neutral, never a fault`() {
        assertThat(headerTone(fixtures.NOT_WATCHING_STOPPED)).isEqualTo(NjBadgeTone.Neutral)
        assertThat(headerTone(fixtures.STARTING)).isEqualTo(NjBadgeTone.Neutral)
        assertThat(headerTone(fixtures.NOT_KNOWN)).isEqualTo(NjBadgeTone.Neutral)
        assertThat(headerTone(fixtures.NOT_AVAILABLE)).isEqualTo(NjBadgeTone.Neutral)
    }

    @Test
    fun `every headline has an icon the symbol font holds`() {
        HealthHeadline.entries.forEach { headline ->
            assertThat(dev.nightjar.mast.ui.design.icon.NjSymbols.names).contains(headerIcon(headline))
        }
    }

    @Test
    fun `every part and action icon is in the symbol font`() {
        MonitoringPart.entries.forEach { part ->
            assertThat(dev.nightjar.mast.ui.design.icon.NjSymbols.names).contains(part.icon())
        }
        ProblemAction.entries.mapNotNull { it.icon() }.forEach { icon ->
            assertThat(dev.nightjar.mast.ui.design.icon.NjSymbols.names).contains(icon)
        }
    }

    @Test
    fun `every cause, part and action has a label`() {
        ProblemCause.entries.forEach { assertThat(it.causeRes()).isNotEqualTo(0) }
        MonitoringPart.entries.forEach {
            assertThat(it.titleRes()).isNotEqualTo(0)
            assertThat(it.effectRes()).isNotEqualTo(0)
        }
        assertThat(ProblemAction.NONE.labelRes()).isNull()
        ProblemAction.entries.filter { it != ProblemAction.NONE }.forEach { assertThat(it.labelRes()).isNotNull() }
        RestartOutcome.entries.forEach { assertThat(it.noteRes()).isNotEqualTo(0) }
    }

    // ---- Problem actions ----

    @Test
    fun `a restart shows only when its source is bound`() {
        val none = fixtures.LIMITED.copy(canRestartMonitoring = false, canRestartModem = false)
        assertThat(actionAvailable(ProblemAction.RESTART_MONITORING, none)).isFalse()
        assertThat(actionAvailable(ProblemAction.RESTART_MODEM, none)).isFalse()
        assertThat(actionAvailable(ProblemAction.RESTART_MONITORING, fixtures.LIMITED)).isTrue()
        assertThat(actionAvailable(ProblemAction.RESTART_MODEM, fixtures.LIMITED)).isTrue()
    }

    @Test
    fun `the root action and the guide always show, the boot module needs its installer`() {
        val bare = HealthUiState()
        assertThat(actionAvailable(ProblemAction.GRANT_ROOT, bare)).isTrue()
        assertThat(actionAvailable(ProblemAction.INSTALL_HOOK, bare)).isTrue()
        assertThat(actionAvailable(ProblemAction.INSTALL_BOOT_MODULE, bare)).isFalse()
        assertThat(actionAvailable(ProblemAction.INSTALL_BOOT_MODULE, bare.copy(bootInstall = BootInstallUi(true)))).isTrue()
        assertThat(actionAvailable(ProblemAction.NONE, fixtures.LIMITED)).isFalse()
    }

    // ---- Coverage ----

    private fun day(vararg spans: CoverageSpanUi) = CoverageDayUi(LocalDate.of(2026, 11, 25), spans.toList())

    @Test
    fun `a day with blind time never reads 100 percent`() {
        val share = dayShare(
            day(
                CoverageSpanUi(0, 99_999, CoverageKind.SEEN),
                CoverageSpanUi(99_999, 100_000, CoverageKind.BLIND),
            ),
        )
        assertThat(share.seenPercent).isEqualTo(99)
    }

    @Test
    fun `a day with no measured time has no percent and unknown time is not seen`() {
        assertThat(dayShare(day()).seenPercent).isNull()
        assertThat(dayShare(day(CoverageSpanUi(0, 1_000, CoverageKind.UNKNOWN))).seenPercent).isNull()
        val share = dayShare(
            day(CoverageSpanUi(0, 1_000, CoverageKind.UNKNOWN), CoverageSpanUi(1_000, 2_000, CoverageKind.SEEN)),
        )
        assertThat(share.seenPercent).isEqualTo(100)
        assertThat(share.totalMs).isEqualTo(2_000)
    }

    @Test
    fun `the gap summary counts the gaps, adds their time and names the longest with its cause`() {
        val coverage = fixtures.coverage().copy(
            days = listOf(
                day(
                    CoverageSpanUi(0, 1_000, CoverageKind.BLIND, BlindCause.MODEM_RESTART),
                    CoverageSpanUi(5_000, 9_000, CoverageKind.BLIND, BlindCause.BOOT_GAP),
                    CoverageSpanUi(9_000, 20_000, CoverageKind.SEEN),
                ),
            ),
        )
        val summary = gapSummary(coverage)
        assertThat(summary.count).isEqualTo(2)
        assertThat(summary.totalMs).isEqualTo(5_000)
        assertThat(summary.longest?.cause).isEqualTo(BlindCause.BOOT_GAP)
    }

    @Test
    fun `a healthy week has no gap`() {
        val coverage = fixtures.coverage().copy(days = listOf(day(CoverageSpanUi(0, 1_000, CoverageKind.SEEN))))
        val summary = gapSummary(coverage)
        assertThat(summary.count).isEqualTo(0)
        assertThat(summary.longest).isNull()
    }

    // ---- Not on this phone ----

    @Test
    fun `the group holds the parts that cannot run here and each refusal once in plain words`() {
        val items = notHereItems(fixtures.NOT_ON_THIS_PHONE)
        assertThat(items.first()).isEqualTo(NotHereItem.Part(MonitoringPart.PROTECTION))
        val refusals = items.filterIsInstance<NotHereItem.Refusal>().map { it.textRes }
        assertThat(refusals).containsExactly(
            R.string.health_modem_refuses_reject_events,
            R.string.health_modem_refuses_log_memory,
            R.string.health_modem_refuses_other,
        ).inOrder()
    }

    @Test
    fun `a capability source that this phone lacks goes in the group and a live one stays in Sources`() {
        val items = notHereItems(fixtures.NOT_ON_THIS_PHONE)
        assertThat(items).contains(NotHereItem.Capability(CapabilitySourceKind.SECURITY_EVENTS))
        assertThat(items).doesNotContain(NotHereItem.Capability(CapabilitySourceKind.ANDROID_RADIO))
    }

    @Test
    fun `a stock phone has no not-on-this-phone group`() {
        assertThat(notHereItems(fixtures.LIVE)).isEmpty()
        assertThat(notHereItems(HealthUiState(parts = listOf(PartUi(MonitoringPart.STORE, SourceState.UNKNOWN))))).isEmpty()
    }

    // ---- Restart marks ----

    @Test
    fun `restart marks sit on the day and at the time of the restart`() {
        val zone = ZoneOffset.UTC
        val noon = fixtures.DAY_START + 12 * fixtures.HOUR
        val marks = restartMarks(listOf(RestartUi(noon, 1_000, null)), fixtures.NOW, zone)
        assertThat(marks).hasSize(1)
        assertThat(marks.single().dayIndex).isEqualTo(6)
        assertThat(marks.single().dayFraction).isWithin(0.0001f).of(0.5f)
        assertThat(marks.single().filled).isTrue()
    }

    @Test
    fun `a restart before the week has no mark`() {
        val old = fixtures.DAY_START - 8 * fixtures.DAY
        assertThat(restartMarks(listOf(RestartUi(old, 1_000, null)), fixtures.NOW, ZoneOffset.UTC)).isEmpty()
        val future = fixtures.DAY_START + 2 * fixtures.DAY
        assertThat(restartMarks(listOf(RestartUi(future, 1_000, null)), fixtures.NOW, ZoneOffset.UTC)).isEmpty()
    }

    // ---- Text ----

    @Test
    fun `a refused request gets a sentence and never its code`() {
        assertThat(modemRefusalTextRes(listOf("x_unknown", "y_unknown"))).containsExactly(R.string.health_modem_refuses_other)
        assertThat(modemLimitTextRes(false)).isEmpty()
        assertThat(modemLimitTextRes(true)).containsExactly(R.string.health_modem_limit)
    }

    @Test
    fun `the source state words are neutral for not known and not available`() {
        assertThat(SourceState.UNKNOWN.sourceWordRes()).isEqualTo(R.string.source_state_not_known)
        assertThat(SourceState.NOT_AVAILABLE.sourceWordRes()).isEqualTo(R.string.source_state_not_known)
    }

    @Test
    fun `every capability source has a title, a sub line and an icon in the symbol font`() {
        CapabilitySourceKind.entries.forEach {
            assertThat(it.titleRes()).isNotEqualTo(0)
            assertThat(it.subRes()).isNotEqualTo(0)
            assertThat(dev.nightjar.mast.ui.design.icon.NjSymbols.names).contains(it.icon())
        }
    }

    @Test
    fun `the encrypted logs line shows only when the profile says so`() {
        assertThat(MonitoringPart.MODEM_LOGS.subRes(logsEncrypted = true)).isEqualTo(R.string.part_sub_modem_logs_encrypted)
        assertThat(MonitoringPart.MODEM_LOGS.subRes(logsEncrypted = false)).isEqualTo(R.string.part_sub_modem_logs)
    }

    @Test
    fun `since says the clock time today and the weekday before`() {
        val zone = ZoneOffset.UTC
        val locale = java.util.Locale.UK
        val earlier = fixtures.DAY_START + 6 * fixtures.HOUR + 41 * fixtures.MINUTE
        assertThat(sinceText(earlier, fixtures.NOW, zone, locale)).isEqualTo("06:41")
        // 25 November 2026 is a Wednesday, so the day before is a Tuesday.
        assertThat(sinceText(earlier - fixtures.DAY, fixtures.NOW, zone, locale)).isEqualTo("Tue 06:41")
    }
}
