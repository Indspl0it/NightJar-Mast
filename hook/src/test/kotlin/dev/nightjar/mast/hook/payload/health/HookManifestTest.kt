package dev.nightjar.mast.hook.payload.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.HookReport
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test

class HookManifestModelTest {
    private val model = HookManifestModel()
    private val killed = mutableSetOf<String>()

    private fun snapshot(): HookManifest = model.snapshot(IDENTITY) { it in killed }

    private fun stateOf(id: String): HookHealthState? = snapshot().hooks.firstOrNull { it.hookId == id }?.state

    @Test
    fun installedPluginWithHooksIsActive() {
        model.apply(HookReport.Installed("emergency_observe", hooks = 2, unresolved = 0))

        assertThat(snapshot().hooks).containsExactly(ManifestEntry("emergency_observe", HookHealthState.ACTIVE, 0))
    }

    @Test
    fun pluginWhoseTargetsAllFailedIsUnresolved() {
        model.apply(HookReport.Unresolved("oplus_keylog", "Cls#m", "class not found"))
        model.apply(HookReport.Installed("oplus_keylog", hooks = 0, unresolved = 1))

        assertThat(stateOf("oplus_keylog")).isEqualTo(HookHealthState.UNRESOLVED)
    }

    @Test
    fun partlyResolvedPluginStaysActive() {
        model.apply(HookReport.Installed("emergency_observe", hooks = 1, unresolved = 1))

        assertThat(stateOf("emergency_observe")).isEqualTo(HookHealthState.ACTIVE)
    }

    @Test
    fun pluginWithNoTargetsIsActive() {
        model.apply(HookReport.Installed("hook_health_phone", hooks = 0, unresolved = 0))

        assertThat(stateOf("hook_health_phone")).isEqualTo(HookHealthState.ACTIVE)
    }

    @Test
    fun failuresAreCountedAndDisableWins() {
        model.apply(HookReport.Installed("esim_observe", hooks = 1, unresolved = 0))
        repeat(3) { model.apply(HookReport.Failed("esim_observe", "before", "IllegalStateException", it + 1)) }
        model.apply(HookReport.Disabled("esim_observe", "failed: IllegalStateException"))
        killed += "esim_observe"

        assertThat(snapshot().hooks.single()).isEqualTo(ManifestEntry("esim_observe", HookHealthState.DISABLED, 3))
    }

    @Test
    fun switchedOffPluginIsKilled() {
        model.apply(HookReport.Installed("cb_log", hooks = 1, unresolved = 0))
        killed += "cb_log"

        assertThat(stateOf("cb_log")).isEqualTo(HookHealthState.KILLED)
    }

    @Test
    fun skippedPluginWithValidIdIsDisabledAndClassNamesAreLeftOut() {
        model.apply(HookReport.Skipped("dev.example.BrokenPlugin", "create failed: LinkageError"))
        model.apply(HookReport.Skipped("broken_plugin", "check failed: NullPointerException"))

        assertThat(snapshot().hooks).containsExactly(ManifestEntry("broken_plugin", HookHealthState.DISABLED, 0))
    }

    @Test
    fun duplicateIdSkipDoesNotOverwriteTheLoadedPlugin() {
        model.apply(HookReport.Installed("emergency_observe", hooks = 1, unresolved = 0))
        model.apply(HookReport.Skipped("emergency_observe", "duplicate id"))

        assertThat(stateOf("emergency_observe")).isEqualTo(HookHealthState.ACTIVE)
    }

    @Test
    fun channelAndDropReportsAreNotHooks() {
        model.apply(HookReport.BackgroundDropped("hook_channel", 4))

        assertThat(snapshot().hooks).isEmpty()
    }

    @Test
    fun trackedHooksAreBounded() {
        repeat(HookManifestModel.MAX_HOOKS + 10) { model.apply(HookReport.Installed("hook_$it", 1, 0)) }

        assertThat(snapshot().hooks).hasSize(HookManifestModel.MAX_HOOKS)
    }

    @Test
    fun eachTargetKeepsItsOwnStateAndReason() {
        model.apply(HookReport.Hooked("ims_gate", "A#one"))
        model.apply(HookReport.Unresolved("ims_gate", "B#two", "NoSuchMethodException; gone\nnow"))
        model.apply(HookReport.Installed("ims_gate", hooks = 1, unresolved = 1))

        val entry = snapshot().hooks.single()
        assertThat(entry.state).isEqualTo(HookHealthState.ACTIVE)
        assertThat(entry.targets).containsExactly(
            ManifestTarget("A#one", TargetHealthState.INSTALLED),
            ManifestTarget("B#two", TargetHealthState.UNRESOLVED, "NoSuchMethodException, gone now"),
        ).inOrder()
    }

    @Test
    fun aTargetThatHooksLaterReplacesItsUnresolvedState() {
        model.apply(HookReport.Unresolved("oplus_keylog", "A#one", "ClassNotFoundException"))
        model.apply(HookReport.Hooked("oplus_keylog", "A#one"))

        assertThat(snapshot().hooks.single().targets).containsExactly(ManifestTarget("A#one", TargetHealthState.INSTALLED))
    }

    @Test
    fun targetsPerPluginAreBounded() {
        repeat(HookManifestModel.MAX_TARGETS + 5) { model.apply(HookReport.Hooked("busy_hook", "A#m$it")) }

        assertThat(snapshot().hooks.single().targets).hasSize(HookManifestModel.MAX_TARGETS)
    }

    @Test
    fun entriesAreSortedById() {
        model.apply(HookReport.Installed("zeta", 1, 0))
        model.apply(HookReport.Installed("alpha", 1, 0))

        assertThat(snapshot().hooks.map { it.hookId }).containsExactly("alpha", "zeta").inOrder()
    }

    @Test
    fun throwingKillSwitchReaderReadsAsNotKilled() {
        model.apply(HookReport.Installed("cb_log", 1, 0))

        val manifest = model.snapshot(IDENTITY) { error("switch read failed") }

        assertThat(manifest.hooks.single().state).isEqualTo(HookHealthState.ACTIVE)
    }
}

class HookManifestEventsTest {
    @Test
    fun manifestTravelsAsAGenericFrameworkEventOfTheHookBackend() {
        val manifest = HookManifest(
            IDENTITY,
            listOf(
                ManifestEntry("emergency_observe", HookHealthState.ACTIVE, 0),
                ManifestEntry("esim_observe", HookHealthState.DISABLED, 3),
            ),
        )

        val event = HookManifestEvents.toEvent(manifest, elapsedNanos = 5_000L, wallMillis = 9L)

        assertThat(event.source).isEqualTo(Source.SOURCE_FW)
        assertThat(event.backend).isEqualTo("hook")
        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
        assertThat(event.sim).isEqualTo(-1)
        assertThat(event.seq).isEqualTo(5_000L)
        assertThat(event.ts_elapsed_ns).isEqualTo(5_000L)
        assertThat(event.ts_wall_ms).isEqualTo(9L)
        val body = event.generic_event!!
        assertThat(body.type).isEqualTo(HookManifestEvents.TYPE)
        assertThat(body.fields).containsEntry("process", "com.android.phone")
        assertThat(body.fields).containsEntry("api", "35")
        assertThat(body.fields).containsEntry("oem", "OnePlus")
        assertThat(body.fields).containsEntry("hook_count", "2")
        assertThat(body.fields).containsEntry("hook.emergency_observe", "active;failures=0")
        assertThat(body.fields).containsEntry("hook.esim_observe", "disabled;failures=3")
    }

    @Test
    fun eachTargetTravelsOnItsOwnLine() {
        val manifest = HookManifest(
            IDENTITY,
            listOf(
                ManifestEntry(
                    "ims_gate",
                    HookHealthState.ACTIVE,
                    0,
                    listOf(
                        ManifestTarget("A#one", TargetHealthState.INSTALLED),
                        ManifestTarget("B#two", TargetHealthState.UNRESOLVED, "ClassNotFoundException"),
                    ),
                ),
            ),
        )

        val fields = HookManifestEvents.toEvent(manifest, 1L, 1L).generic_event!!.fields

        assertThat(fields).containsEntry("hook.ims_gate.t0", "installed;A#one;")
        assertThat(fields).containsEntry("hook.ims_gate.t1", "unresolved;B#two;ClassNotFoundException")
    }

    @Test
    fun encodedManifestEventStaysWithinTheChannelLimit() {
        val hooks = (0 until HookManifestModel.MAX_HOOKS).map {
            ManifestEntry("h".repeat(60) + it, HookHealthState.UNRESOLVED, Long.MAX_VALUE)
        }
        val event = HookManifestEvents.toEvent(HookManifest(IDENTITY, hooks), 1L, 1L)

        assertThat(NormalizedEvent.ADAPTER.encode(event).size).isLessThan(64 * 1024)
    }
}

class HookManifestReporterTest {
    private val reports = mutableListOf<HookReport>()
    private val killed = mutableSetOf<String>()
    private val sent = mutableListOf<NormalizedEvent>()
    private var sendWorks = true
    private var now = 1_000L

    private val reporter = HookManifestReporter(
        drain = { reports.toList().also { reports.clear() } },
        isKilled = { it in killed },
        identity = { IDENTITY },
        send = { event -> if (sendWorks) sent += event; sendWorks },
        elapsedNanos = { now },
        wallMillis = { 7L },
    )

    @Test
    fun firstReportSendsTheManifestOfTheInstalledPlugins() {
        reports += HookReport.Installed("emergency_observe", 1, 0)

        reporter.reportNow()

        assertThat(sent).hasSize(1)
        assertThat(sent.single().generic_event!!.fields).containsEntry("hook.emergency_observe", "active;failures=0")
    }

    @Test
    fun firstReportSendsAnEmptyManifestToo() {
        reporter.reportNow()

        assertThat(sent).hasSize(1)
        assertThat(sent.single().generic_event!!.fields).containsEntry("hook_count", "0")
    }

    @Test
    fun unchangedStateIsNotResent() {
        reports += HookReport.Installed("emergency_observe", 1, 0)
        reporter.reportNow()
        now += 500_000_000L
        reporter.reportNow()

        assertThat(sent).hasSize(1)
    }

    @Test
    fun stateChangeIsResentAtTheNextEvent() {
        reports += HookReport.Installed("emergency_observe", 1, 0)
        reporter.reportNow()
        reports += HookReport.Disabled("emergency_observe", "3 failures")
        now += 500_000_000L
        reporter.reportNow()

        assertThat(sent).hasSize(2)
        assertThat(sent.last().generic_event!!.fields).containsEntry("hook.emergency_observe", "disabled;failures=0")
        assertThat(sent.last().seq).isGreaterThan(sent.first().seq)
    }

    @Test
    fun killSwitchChangeIsResentWithoutAnyReport() {
        reports += HookReport.Installed("cb_log", 1, 0)
        reporter.reportNow()
        killed += "cb_log"
        reporter.reportNow()

        assertThat(sent.last().generic_event!!.fields).containsEntry("hook.cb_log", "killed;failures=0")
    }

    @Test
    fun aRefusedSendIsSentAtTheNextEvent() {
        sendWorks = false
        reports += HookReport.Installed("emergency_observe", 1, 0)
        reporter.reportNow()
        sendWorks = true
        reporter.reportNow()

        assertThat(sent).hasSize(1)
    }

    @Test
    fun throwingDrainOrSendNeverEscapes() {
        val broken = HookManifestReporter(
            drain = { error("drain failed") },
            isKilled = { false },
            identity = { IDENTITY },
            send = { error("send failed") },
            elapsedNanos = { 1L },
            wallMillis = { 1L },
        )

        broken.reportNow()
        broken.reportNow()
    }

    @Test
    fun aNewAppSessionGetsTheFullManifestAgain() {
        var sessions = 0L
        val withSessions = HookManifestReporter(
            drain = { reports.toList().also { reports.clear() } },
            isKilled = { it in killed },
            identity = { IDENTITY },
            send = { event -> if (sendWorks) sent += event; sendWorks },
            elapsedNanos = { now },
            wallMillis = { 7L },
            connections = { sessions },
        )
        reports += HookReport.Installed("emergency_observe", 1, 0)
        withSessions.reportNow()
        now += 500_000_000L
        assertThat(withSessions.reportNow()).isFalse()

        sessions = 1L
        now += 500_000_000L
        assertThat(withSessions.reportNow()).isTrue()
        now += 500_000_000L
        assertThat(withSessions.reportNow()).isFalse()

        // The app restarts: the next session gets the unchanged manifest once more.
        sessions = 2L
        now += 500_000_000L
        assertThat(withSessions.reportNow()).isTrue()

        assertThat(sent).hasSize(3)
        assertThat(sent.map { it.generic_event!!.fields["hook.emergency_observe"] }.toSet())
            .containsExactly("active;failures=0")
    }

    @Test
    fun aRefusedResendForANewSessionIsSentAtTheNextEvent() {
        var sessions = 0L
        val withSessions = HookManifestReporter(
            drain = { emptyList() },
            isKilled = { false },
            identity = { IDENTITY },
            send = { event -> if (sendWorks) sent += event; sendWorks },
            elapsedNanos = { now },
            wallMillis = { 7L },
            connections = { sessions },
        )
        withSessions.reportNow()
        sessions = 1L
        sendWorks = false
        withSessions.reportNow()
        sendWorks = true
        now += 500_000_000L

        assertThat(withSessions.reportNow()).isTrue()
        assertThat(sent).hasSize(2)
    }

    @Test
    fun anUnchangedManifestIsNeverResentBecauseTimePassed() {
        reports += HookReport.Installed("emergency_observe", 1, 0)
        reporter.reportNow()

        now += 24L * 3_600_000_000_000L
        assertThat(reporter.reportNow()).isFalse()

        assertThat(sent).hasSize(1)
    }

    @Test
    fun aMarkedResendSendsTheUnchangedManifestOnce() {
        reports += HookReport.Installed("emergency_observe", 1, 0)
        reporter.reportNow()
        assertThat(reporter.reportNow()).isFalse()

        reporter.markResend()

        assertThat(reporter.reportNow()).isTrue()
        assertThat(reporter.reportNow()).isFalse()
        assertThat(sent).hasSize(2)
    }

    @Test
    fun aThrowingSessionReaderKeepsTheLastSession() {
        var fail = false
        val withSessions = HookManifestReporter(
            drain = { emptyList() },
            isKilled = { false },
            identity = { IDENTITY },
            send = { event -> sent += event; true },
            elapsedNanos = { now },
            wallMillis = { 7L },
            connections = { if (fail) error("broken") else 1L },
        )
        withSessions.reportNow()
        fail = true
        now += 500_000_000L

        assertThat(withSessions.reportNow()).isFalse()
        assertThat(sent).hasSize(1)
    }

    @Test
    fun seqNeverGoesBackwards() {
        reporter.reportNow()
        reports += HookReport.Installed("a_hook", 1, 0)
        now -= 10L
        reporter.reportNow()

        assertThat(sent[1].seq).isGreaterThan(sent[0].seq)
    }
}

private val IDENTITY = ProcessIdentity(process = "com.android.phone", apiLevel = 35, oem = "OnePlus")
