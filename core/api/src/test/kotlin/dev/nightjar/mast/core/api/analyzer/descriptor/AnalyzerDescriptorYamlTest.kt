package dev.nightjar.mast.core.api.analyzer.descriptor

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerSamples.IDENTITY_REQUEST
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerSamples.replaced
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerSamples.without
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import nightjar.contract.v1.Confidence
import dev.nightjar.mast.dal.api.capability.Tier
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class AnalyzerDescriptorYamlTest {

    private fun problemsOf(yaml: String): List<AnalyzerDescriptorProblem> =
        assertThrows(AnalyzerDescriptorException::class.java) { AnalyzerDescriptorYaml.decode(yaml) }.problems

    private fun pathsOf(yaml: String): List<String> = problemsOf(yaml).map { it.path }

    // Required and optional fields

    @Test
    fun `the identity request sample decodes with every field`() {
        val d = AnalyzerSamples.identityRequest()

        assertThat(d.id).isEqualTo("identity_request")
        assertThat(d.version).isEqualTo(5)
        assertThat(d.featureId).isEqualTo("identity_request")
        assertThat(d.kind).isEqualTo(AnalyzerKind.SEQUENCE)
        assertThat(d.requires.all).containsExactly(
            CapabilityId("obs.nas.identity_request"),
            CapabilityId("obs.nas.identity_type"),
        )
        assertThat(d.optional).containsExactly(CapabilityId("obs.nas.security_mode"), CapabilityId("obs.cell.serving"))
        assertThat(d.unavailable.map { it.state }).containsExactly(UnavailableState.NEEDS_INSTALL, UnavailableState.NEEDS_PERMISSION)
        assertThat(d.unavailable.first().reason).isEqualTo(StringRef("@string/identity_request_needs_install"))
        assertThat(d.minInstallLevel).isEqualTo(InstallLevel.L1)
        assertThat(d.consumes).containsExactly("IdentityRequested", "SecurityModeObserved", "RegistrationState").inOrder()
        assertThat(d.minConfidence).isEqualTo(MinConfidence.MEDIUM)
        assertThat(d.defaultEnabled).isTrue()
        assertThat(d.severityOut).containsExactly(RawSeverity.HIGH, RawSeverity.LOW, RawSeverity.INFO)
        assertThat(d.states).containsExactly("idle", "attaching", "secured").inOrder()
        assertThat(d.transitions).hasSize(6)
        assertThat(d.transitions[1].event).isEqualTo("IdentityRequested")
        assertThat(d.transitions[1].guard).startsWith("event.identity_type == IMSI")
        assertThat(d.transitions[1].emit).isEqualTo(Emit("imsi_before_security", RawSeverity.HIGH))
        assertThat(d.transitions[5].event).isNull()
        assertThat(d.transitions[5].after).isEqualTo(After.Elapsed(30.minutes, "30m"))
        assertThat(d.tiers).isEmpty()
        assertThat(d.gates).containsExactly(GateId.ATTACH_WINDOW, GateId.ROAMING_FOREIGN_PLMN)
        assertThat(d.fpNote).isEqualTo(StringRef("@string/identity_request_fp_note"))
        assertThat(d.strings.innocentCauses).hasSize(1)
        assertThat(d.strings.learnMore).isEqualTo(StringRef("@string/identity_request_learn_more"))
        assertThat(d.sources.single().url).startsWith("https://")
        assertThat(d.changelog.map { it.version }).containsExactly(5, 4).inOrder()
        assertThat(d.budgetMs).isEqualTo(2)
        assertThat(d.implementation).isNull()
    }

    @Test
    fun `every required field is required`() {
        for (field in AnalyzerSamples.REQUIRED_FIELDS) {
            val problems = problemsOf(without(IDENTITY_REQUEST, field))
            assertThat(problems.map { it.path }).contains(field)
        }
    }

    @Test
    fun `the optional fields can be left out`() {
        var yaml = IDENTITY_REQUEST
        for (field in listOf("optional", "unavailable", "min_install_level", "fp_note", "budget_ms")) {
            yaml = without(yaml, field)
        }
        val d = AnalyzerDescriptorYaml.decode(yaml)

        assertThat(d.optional).isEmpty()
        assertThat(d.unavailable).isEmpty()
        assertThat(d.minInstallLevel).isNull()
        assertThat(d.fpNote).isNull()
    }

    @Test
    fun `the budget is 2 ms per batch when absent`() {
        val d = AnalyzerDescriptorYaml.decode(without(IDENTITY_REQUEST, "budget_ms"))
        assertThat(d.budgetMs).isEqualTo(AnalyzerDescriptor.DEFAULT_BUDGET_MS)
        assertThat(AnalyzerDescriptor.DEFAULT_BUDGET_MS).isEqualTo(2)
    }

    @Test
    fun `the budget must be from 1 to 100 ms`() {
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "budget_ms", "budget_ms: 0"))).contains("budget_ms")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "budget_ms", "budget_ms: 101"))).contains("budget_ms")
        val d = AnalyzerDescriptorYaml.decode(replaced(IDENTITY_REQUEST, "budget_ms", "budget_ms: 100"))
        assertThat(d.budgetMs).isEqualTo(100)
    }

    @Test
    fun `unknown fields and explicit nulls are errors`() {
        assertThat(problemsOf("$IDENTITY_REQUEST\nanalyser_note: x")).isNotEmpty()
        assertThat(problemsOf(replaced(IDENTITY_REQUEST, "fp_note", "fp_note: null"))).isNotEmpty()
        assertThat(problemsOf(replaced(IDENTITY_REQUEST, "min_install_level", "min_install_level: null"))).isNotEmpty()
    }

    @Test
    fun `the kind must be one of the five kinds`() {
        assertThat(AnalyzerKind.entries.map { it.name.lowercase() })
            .containsExactly("sequence", "rate", "signature", "consistency", "health").inOrder()
        assertThat(problemsOf(replaced(IDENTITY_REQUEST, "kind", "kind: predicate"))).isNotEmpty()
    }

    @Test
    fun `bad values in plain fields are errors with their path`() {
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "version", "version: 0"))).contains("version")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "id", "id: det04_identity"))).contains("id")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "id", "id: IdentityRequest"))).contains("id")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "consumes", "consumes: []"))).contains("consumes")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "consumes", "consumes: [identity_requested]")))
            .contains("consumes[0]")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "severity_out", "severity_out: []"))).contains("severity_out")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "gates", "gates: [attach_window, attach_window]")))
            .contains("gates")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "optional", "optional: [obs.nas.identity_type]")))
            .contains("optional[0]")
        assertThat(problemsOf(replaced(IDENTITY_REQUEST, "gates", "gates: [ATTACH_WINDOW]"))).isNotEmpty()
        assertThat(problemsOf(replaced(IDENTITY_REQUEST, "optional", "optional: [nas.identity]"))).isNotEmpty()
        assertThat(problemsOf(replaced(IDENTITY_REQUEST, "min_confidence", "min_confidence: CONFIDENCE_HIGH")))
            .isNotEmpty()
    }

    @Test
    fun `each unavailable state occurs at most one time`() {
        val yaml = replaced(
            IDENTITY_REQUEST,
            "unavailable",
            """
            unavailable:
              - { state: degraded, reason: "@string/a" }
              - { state: degraded, reason: "@string/b" }
            """,
        )
        assertThat(pathsOf(yaml)).contains("unavailable")
    }

    @Test
    fun `unavailable states map to registry statuses`() {
        assertThat(UnavailableState.entries.map { it.status }).doesNotContain(AvailabilityStatus.AVAILABLE)
        assertThat(UnavailableState.entries.map { it.status }.toSet())
            .isEqualTo(AvailabilityStatus.entries.toSet() - AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun `min confidence accepts events at or above it and never an unknown confidence`() {
        assertThat(MinConfidence.MEDIUM.accepts(Confidence.CONFIDENCE_HIGH)).isTrue()
        assertThat(MinConfidence.MEDIUM.accepts(Confidence.CONFIDENCE_MEDIUM)).isTrue()
        assertThat(MinConfidence.MEDIUM.accepts(Confidence.CONFIDENCE_LOW)).isFalse()
        assertThat(MinConfidence.HIGH.accepts(Confidence.CONFIDENCE_MEDIUM)).isFalse()
        assertThat(MinConfidence.LOW.accepts(Confidence.CONFIDENCE_LOW)).isTrue()
        for (min in MinConfidence.entries) {
            assertThat(min.accepts(Confidence.CONFIDENCE_UNSPECIFIED)).isFalse()
        }
    }

    @Test
    fun `the changelog needs unique versions, real dates and the current version`() {
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "changelog", "changelog: []"))).contains("changelog")
        val missingCurrent = replaced(
            IDENTITY_REQUEST,
            "changelog",
            """changelog: [{ version: 4, date: "2026-10-01", change: "Old." }]""",
        )
        assertThat(pathsOf(missingCurrent)).contains("changelog")
        val duplicate = replaced(
            IDENTITY_REQUEST,
            "changelog",
            """
            changelog:
              - { version: 5, date: "2026-11-01", change: "A." }
              - { version: 5, date: "2026-11-02", change: "B." }
            """,
        )
        assertThat(pathsOf(duplicate)).contains("changelog")
        val future = replaced(
            IDENTITY_REQUEST,
            "changelog",
            """
            changelog:
              - { version: 6, date: "2026-12-01", change: "Not yet." }
              - { version: 5, date: "2026-11-01", change: "A." }
            """,
        )
        assertThat(pathsOf(future)).contains("changelog[0].version")
        val badDate = replaced(
            IDENTITY_REQUEST,
            "changelog",
            """changelog: [{ version: 5, date: "2026-02-30", change: "A." }]""",
        )
        assertThat(pathsOf(badDate)).contains("changelog[0].date")
        val blank = replaced(
            IDENTITY_REQUEST,
            "changelog",
            """changelog: [{ version: 5, date: "2026-11-01", change: "  " }]""",
        )
        assertThat(pathsOf(blank)).contains("changelog[0].change")
    }

    @Test
    fun `sources need a citation and only HTTPS links`() {
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "sources", "sources: []"))).contains("sources")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "sources", """sources: [{ ref: " " }]""")))
            .contains("sources[0].ref")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "sources", """sources: [{ ref: "a", url: "http://x.org" }]""")))
            .contains("sources[0].url")
    }

    @Test
    fun `strings need a title and a summary and accept no plain text`() {
        val noTitle = replaced(IDENTITY_REQUEST, "strings", """strings: { summary: "@string/a" }""")
        assertThat(pathsOf(noTitle)).contains("strings.title")
        val plainText = replaced(IDENTITY_REQUEST, "strings", """strings: { title: "Identity", summary: "@string/a" }""")
        assertThat(problemsOf(plainText)).isNotEmpty()
    }

    // Kind-specific fields

    @Test
    fun `a sequence analyzer needs states and transitions`() {
        assertThat(pathsOf(without(IDENTITY_REQUEST, "states"))).contains("states")
        assertThat(pathsOf(without(IDENTITY_REQUEST, "transitions"))).contains("transitions")
    }

    @Test
    fun `transitions refer to known states and consumed events`() {
        val d = AnalyzerSamples.identityRequest()
        val broken = d.copy(
            transitions = listOf(
                Transition(from = "nowhere", event = "PagingObserved", to = "elsewhere", emit = d.transitions[1].emit),
            ),
        )
        assertThat(broken.problems().map { it.path })
            .containsAtLeast("transitions[0].from", "transitions[0].to", "transitions[0].on")
    }

    @Test
    fun `a transition needs on, after or both`() {
        val d = AnalyzerSamples.identityRequest()
        val neither = d.copy(transitions = d.transitions + Transition(from = "idle", to = "idle"))
        assertThat(neither.problems().map { it.path }).contains("transitions[6]")
        val both = d.copy(
            transitions = d.transitions +
                Transition(from = "idle", event = "RegistrationState", after = After.Events(3), to = "idle"),
        )
        assertThat(both.problems()).isEmpty()
    }

    @Test
    fun `after is a count of events or a duration`() {
        assertThat(After.parseOrNull("1 event")).isEqualTo(After.Events(1))
        assertThat(After.parseOrNull("5 events")).isEqualTo(After.Events(5))
        assertThat(After.parseOrNull("10000 events")).isEqualTo(After.Events(After.MAX_EVENTS))
        assertThat(After.parseOrNull("30s")).isEqualTo(After.Elapsed(30.seconds, "30s"))
        assertThat(After.parseOrNull("5m")).isEqualTo(After.Elapsed(5.minutes, "5m"))
        for (bad in listOf("0 events", "10001 events", "-1 events", "events", "3  events", "0s", "1.5m", "366d", "5", "5 m", "")) {
            assertThat(After.parseOrNull(bad)).isNull()
        }
        assertThat(After.Events(1).text).isEqualTo("1 event")
        assertThat(After.Events(2).text).isEqualTo("2 events")
        assertThrows(IllegalArgumentException::class.java) { After.Events(0) }
    }

    @Test
    fun `a bad after value is a decode error`() {
        val yaml = IDENTITY_REQUEST.replace("after: 30m", "after: soon")
        assertThat(problemsOf(yaml)).isNotEmpty()
        val events = AnalyzerDescriptorYaml.decode(IDENTITY_REQUEST.replace("after: 30m", "after: 3 events"))
        assertThat(events.transitions[5].after).isEqualTo(After.Events(3))
    }

    @Test
    fun `a sequence analyzer without an implementation needs a transition that emits`() {
        val d = AnalyzerSamples.identityRequest()
        val silent = d.copy(transitions = d.transitions.map { it.copy(emit = null) }, signals = emptyList())
            .copy(signalClass = SignalClass.WEAK, incidentType = IncidentType.UNTRUSTED_TOWER)
        assertThat(silent.problems().map { it.path }).contains("transitions")
        val kotlin = silent.copy(implementation = "kotlin:dev.nightjar.mast.detection.analyzers.identity_request.Analyzer")
        assertThat(kotlin.problems()).isEmpty()
    }

    @Test
    fun `states must be unique and lower snake case`() {
        val d = AnalyzerSamples.identityRequest()
        assertThat(d.copy(states = d.states + "idle").problems().map { it.path }).contains("states")
        assertThat(d.copy(states = d.states + "Idle").problems().map { it.path }).contains("states[3]")
    }

    @Test
    fun `an emit severity must be in severity_out`() {
        val yaml = replaced(IDENTITY_REQUEST, "severity_out", "severity_out: [HIGH, LOW]")
        assertThat(pathsOf(yaml)).contains("transitions[4].emit.severity")
    }

    @Test
    fun `an emit severity can be a guard expression whose leaves are severities`() {
        val severity = EmitSeverity.of("count(IdentityRequested, 10m) >= 3 ? HIGH : roaming() ? LOW : INFO")
        assertThat(severity).isInstanceOf(EmitSeverity.Conditional::class.java)
        assertThat(severity.leaves()).containsExactly(RawSeverity.HIGH, RawSeverity.LOW, RawSeverity.INFO)
        assertThat(EmitSeverity.of("LOW")).isEqualTo(EmitSeverity.Fixed(RawSeverity.LOW))

        val yaml = IDENTITY_REQUEST.replace(
            "{ reason: imsi_before_security, severity: HIGH }",
            "{ reason: imsi_before_security, severity: \"seen(RegistrationState, 1m) ? HIGH : LOW\" }",
        )
        val d = AnalyzerDescriptorYaml.decode(yaml)
        assertThat(d.transitions[1].emit?.severity?.leaves()).containsExactly(RawSeverity.HIGH, RawSeverity.LOW)
        assertThat(AnalyzerDescriptorYaml.decode(AnalyzerDescriptorYaml.encode(d))).isEqualTo(d)
    }

    @Test
    fun `every severity leaf must be in severity_out and be a severity`() {
        val d = AnalyzerSamples.identityRequest()
        fun pathsWith(severity: String): List<String> {
            val t = d.transitions[1].copy(emit = Emit("imsi_before_security", EmitSeverity.of(severity)))
            return d.copy(
                severityOut = listOf(RawSeverity.HIGH, RawSeverity.LOW, RawSeverity.INFO).filter { it != RawSeverity.INFO },
                transitions = d.transitions.mapIndexed { i, old -> if (i == 1) t else old }.filterIndexed { i, _ -> i != 4 },
                signals = d.signals.filter { it.key != "imei_after_security" },
            ).problems().map { it.path }
        }
        assertThat(pathsWith("roaming() ? HIGH : INFO")).contains("transitions[1].emit.severity")
        assertThat(pathsWith("roaming() ? HIGH : MEDIUM")).contains("transitions[1].emit.severity")
        assertThat(pathsWith("roaming()")).contains("transitions[1].emit.severity")
        assertThat(pathsWith("roaming() ? HIGH :")).contains("transitions[1].emit.severity")
        assertThat(pathsWith("roaming() ? HIGH : LOW")).isEmpty()
        val e = assertThrows(GuardExprException::class.java) { EmitSeverity.of("roaming() ? HIGH : 3").leaves() }
        assertThat(e.position).isEqualTo(19)
    }

    @Test
    fun `tiers are information only and optional`() {
        val d = AnalyzerDescriptorYaml.decode(AnalyzerSamples.RATE)
        assertThat(d.tiers).containsExactly(Tier.T1, Tier.T2)
        assertThat(problemsOf(replaced(AnalyzerSamples.RATE, "tiers", "tiers: [T6]"))).isNotEmpty()
    }

    @Test
    fun `a rate analyzer needs metric, baseline, test and threshold`() {
        val d = AnalyzerDescriptorYaml.decode(AnalyzerSamples.RATE)
        assertThat(d.rateSpec).isEqualTo(RateSpec("identity_exposure_per_hour", "identity_exposure_hourly", RateTest.POISSON, 0.001))
        for (field in listOf("metric", "baseline", "test", "threshold")) {
            assertThat(pathsOf(without(AnalyzerSamples.RATE, field))).contains(field)
        }
    }

    @Test
    fun `the rate tests are poisson, binomial and ewma`() {
        assertThat(RateTest.entries.map { it.name.lowercase() }).containsExactly("poisson", "binomial", "ewma").inOrder()
        assertThat(problemsOf(replaced(AnalyzerSamples.RATE, "test", "test: gauss"))).isNotEmpty()
    }

    @Test
    fun `the rate threshold range depends on the test`() {
        assertThat(pathsOf(replaced(AnalyzerSamples.RATE, "threshold", "threshold: 1.0"))).contains("threshold")
        assertThat(pathsOf(replaced(AnalyzerSamples.RATE, "threshold", "threshold: 0"))).contains("threshold")
        assertThat(pathsOf(replaced(AnalyzerSamples.RATE, "threshold", "threshold: -0.5"))).contains("threshold")
        val ewma = replaced(replaced(AnalyzerSamples.RATE, "test", "test: ewma"), "threshold", "threshold: 3.5")
        assertThat(AnalyzerDescriptorYaml.decode(ewma).threshold).isEqualTo(3.5)
        val d = AnalyzerDescriptorYaml.decode(AnalyzerSamples.RATE)
        assertThat(d.copy(threshold = Double.NaN).problems().map { it.path }).contains("threshold")
        assertThat(d.copy(test = RateTest.EWMA, threshold = Double.POSITIVE_INFINITY).problems().map { it.path })
            .contains("threshold")
    }

    @Test
    fun `a rate analyzer without an implementation needs emit`() {
        assertThat(pathsOf(without(AnalyzerSamples.RATE, "emit"))).contains("emit")
    }

    @Test
    fun `a pure predicate is a signature analyzer with predicate and emit`() {
        val d = AnalyzerDescriptorYaml.decode(AnalyzerSamples.SIGNATURE)
        assertThat(d.kind).isEqualTo(AnalyzerKind.SIGNATURE)
        assertThat(d.predicate).isNotNull()
        assertThat(pathsOf(without(AnalyzerSamples.SIGNATURE, "predicate"))).contains("predicate")
        assertThat(pathsOf(without(AnalyzerSamples.SIGNATURE, "emit"))).contains("emit")
    }

    @Test
    fun `a malformed predicate is an error that names the position`() {
        val yaml = replaced(AnalyzerSamples.SIGNATURE, "predicate", """predicate: "event.enc_alg = EEA0"""")
        val problem = problemsOf(yaml).single { it.path == "predicate" }
        // "event.enc_alg " is 14 characters, so the single "=" is at offset 14.
        assertThat(problem.message).startsWith("Position 14:")
    }

    @Test
    fun `a malformed transition guard is an error that names the transition`() {
        val d = AnalyzerSamples.identityRequest()
        val broken = d.copy(transitions = d.transitions.mapIndexed { i, t -> if (i == 1) t.copy(guard = "loop(1)") else t })
        val problem = broken.problems().single()
        assertThat(problem.path).isEqualTo("transitions[1].if")
        assertThat(problem.message).startsWith("Position 0:")
    }

    @Test
    fun `a Kotlin analyzer sets implementation to kotlin and a class name`() {
        val d = AnalyzerDescriptorYaml.decode(AnalyzerSamples.CONSISTENCY)
        assertThat(d.kotlinClassName).isEqualTo("dev.nightjar.mast.detection.analyzers.cloned_cell.ClonedCellAnalyzer")
        assertThat(d.budgetMs).isEqualTo(5)
        for (bad in listOf("ClonedCellAnalyzer", "java:dev.x.Analyzer", "kotlin:dev.x.analyzer", "kotlin:")) {
            assertThat(d.copy(implementation = bad).problems().map { it.path }).contains("implementation")
        }
    }

    @Test
    fun `consistency and health analyzers do not need a Kotlin implementation`() {
        val consistency = AnalyzerDescriptorYaml.decode(without(AnalyzerSamples.CONSISTENCY, "implementation"))
        assertThat(consistency.implementation).isNull()
        val health = replaced(without(AnalyzerSamples.CONSISTENCY, "implementation"), "kind", "kind: health")
        assertThat(AnalyzerDescriptorYaml.decode(health).kind).isEqualTo(AnalyzerKind.HEALTH)
    }

    @Test
    fun `fields of another kind are errors`() {
        val signature = AnalyzerDescriptorYaml.decode(AnalyzerSamples.SIGNATURE)
        val paths = signature.copy(
            states = listOf("idle"),
            metric = "m",
            baseline = "b",
            test = RateTest.EWMA,
            threshold = 1.0,
        ).problems().map { it.path }
        assertThat(paths).containsAtLeast("states", "metric", "baseline", "test", "threshold")

        val sequence = AnalyzerSamples.identityRequest()
        val sequencePaths = sequence.copy(predicate = "roaming()", emit = Emit("x", RawSeverity.HIGH))
            .problems().map { it.path }
        assertThat(sequencePaths).containsAtLeast("predicate", "emit")
    }

    // Signals

    @Test
    fun `each reason maps to a class and an incident type`() {
        val d = AnalyzerSamples.identityRequest()
        assertThat(d.signalFor("imsi_before_security"))
            .isEqualTo(SignalMapping("imsi_before_security", RawSeverity.HIGH, SignalClass.STRONG, IncidentType.SIM_ID_REQUESTED))
        assertThat(d.signalClassFor("imsi_before_security", RawSeverity.HIGH)).isEqualTo(SignalClass.STRONG)
        assertThat(d.incidentTypeFor("imsi_before_security")).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(d.signalFor("imsi_before_security")?.baselineRate).isFalse()
        val rate = AnalyzerDescriptorYaml.decode(AnalyzerSamples.RATE)
        assertThat(rate.signalFor("identity_exposure_high")?.baselineRate).isTrue()
    }

    @Test
    fun `an entry without a class uses the default of its raw severity`() {
        val d = AnalyzerSamples.identityRequest()
        val entry = checkNotNull(d.signalFor("imsi_in_attach_window_abroad"))
        assertThat(entry.signalClass).isNull()
        assertThat(entry.resolvedClass).isEqualTo(SignalClass.MEDIUM)
        // The raw severity of the entry wins over the severity of the finding.
        assertThat(d.signalClassFor("imsi_in_attach_window_abroad", RawSeverity.HIGH)).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `signals keys are unique and raw severities are in severity_out`() {
        val duplicate = replaced(
            IDENTITY_REQUEST,
            "signals",
            """
            signals:
              - { key: imsi_before_security, raw: HIGH, incident_type: SIM_ID_REQUESTED }
              - { key: imsi_before_security, raw: LOW, incident_type: SIM_ID_REQUESTED }
            """,
        )
        assertThat(pathsOf(duplicate)).contains("signals")
        val rawOutside = replaced(
            AnalyzerSamples.RATE,
            "signals",
            """signals: [{ key: identity_exposure_high, raw: HIGH, incident_type: SIM_ID_REQUESTED }]""",
        )
        assertThat(pathsOf(rawOutside)).contains("signals[0].raw")
        val noIncident = replaced(AnalyzerSamples.RATE, "signals", """signals: [{ key: identity_exposure_high, raw: LOW }]""")
        assertThat(problemsOf(noIncident)).isNotEmpty()
        val noRaw = replaced(AnalyzerSamples.RATE, "signals", """signals: [{ key: identity_exposure_high, incident_type: SIM_ID_REQUESTED }]""")
        assertThat(problemsOf(noRaw)).isNotEmpty()
    }

    @Test
    fun `an emit reason without an incident type is an error at the emit`() {
        val d = AnalyzerSamples.identityRequest()
        val missing = d.copy(signals = d.signals.filter { it.key != "imei_after_security" })
        val problem = missing.problems().single()
        assertThat(problem.path).isEqualTo("transitions[4].emit")
        assertThat(problem.message).contains("imei_after_security")
        // The shorthand pair gives every reason an incident type.
        assertThat(missing.copy(signalClass = SignalClass.WEAK, incidentType = IncidentType.UNTRUSTED_TOWER).problems()).isEmpty()
        // The same rule holds for a Kotlin analyzer.
        val kotlin = missing.copy(implementation = "kotlin:dev.nightjar.mast.detection.analyzers.identity_request.Analyzer")
        assertThat(kotlin.problems().map { it.path }).containsExactly("transitions[4].emit")
    }

    @Test
    fun `a top-level emit reason without an incident type is an error at emit`() {
        val rate = AnalyzerDescriptorYaml.decode(AnalyzerSamples.RATE)
        val renamed = rate.copy(emit = Emit("identity_exposure_spike", RawSeverity.LOW))
        // identity_exposure_spike has no entry, and the old entry is now unused.
        assertThat(renamed.problems().map { it.path }).containsExactly("emit", "signals[0].key")
    }

    @Test
    fun `a Kotlin analyzer without signals must give the shorthand pair`() {
        val consistency = AnalyzerDescriptorYaml.decode(AnalyzerSamples.CONSISTENCY)
        val bare = consistency.copy(signalClass = null, incidentType = null)
        assertThat(bare.problems().map { it.path }).containsExactly("signal_class")
        assertThat(pathsOf(without(without(AnalyzerSamples.CONSISTENCY, "signal_class"), "incident_type")))
            .containsExactly("signal_class")
        val withSignals = bare.copy(signals = listOf(SignalMapping("clone_seen", RawSeverity.HIGH, null, IncidentType.UNTRUSTED_TOWER)))
        assertThat(withSignals.problems()).isEmpty()
    }

    @Test
    fun `the four signal classes include corroboration`() {
        val yaml = replaced(
            IDENTITY_REQUEST,
            "signals",
            """
            signals:
              - { key: imsi_before_security, raw: HIGH, class: CORROBORATION, incident_type: SIM_ID_REQUESTED }
              - { key: imsi_in_attach_window_abroad, raw: LOW, incident_type: SIM_ID_REQUESTED }
              - { key: imei_after_security, raw: INFO, incident_type: SIM_ID_REQUESTED }
            """,
        )
        assertThat(AnalyzerDescriptorYaml.decode(yaml).signalClassFor("imsi_before_security", RawSeverity.HIGH))
            .isEqualTo(SignalClass.CORROBORATION)
        val bad = replaced(
            IDENTITY_REQUEST,
            "signals",
            """
            signals:
              - { key: imsi_before_security, raw: HIGH, class: VERY_STRONG, incident_type: SIM_ID_REQUESTED }
            """,
        )
        assertThat(problemsOf(bad)).isNotEmpty()
    }

    @Test
    fun `a reason without an entry falls back to the default of its severity`() {
        // A reason that only a Kotlin class emits at run time has no entry in the file.
        val d = AnalyzerSamples.identityRequest()
        assertThat(d.signalFor("runtime_only")).isNull()
        assertThat(d.signalClassFor("runtime_only", RawSeverity.INFO)).isEqualTo(SignalClass.WEAK)
        assertThat(d.signalClassFor("runtime_only", RawSeverity.HIGH)).isEqualTo(SignalClass.STRONG)
        assertThat(d.signalClassFor("runtime_only", RawSeverity.LOW)).isEqualTo(SignalClass.MEDIUM)
        assertThat(d.incidentTypeFor("runtime_only")).isNull()
    }

    @Test
    fun `the shorthand pair fills signals for every reason without an entry`() {
        val d = AnalyzerDescriptorYaml.decode(AnalyzerSamples.CONSISTENCY)
        assertThat(d.signals).isEmpty()
        for (severity in RawSeverity.entries) {
            assertThat(d.signalClassFor("any_reason", severity)).isEqualTo(SignalClass.MEDIUM)
        }
        assertThat(d.incidentTypeFor("any_reason")).isEqualTo(IncidentType.UNTRUSTED_TOWER)

        val mixed = AnalyzerSamples.identityRequest().copy(signalClass = SignalClass.WEAK, incidentType = IncidentType.UNTRUSTED_TOWER)
        assertThat(mixed.signalClassFor("imsi_before_security", RawSeverity.HIGH)).isEqualTo(SignalClass.STRONG)
        assertThat(mixed.signalClassFor("runtime_only", RawSeverity.HIGH)).isEqualTo(SignalClass.WEAK)
        assertThat(mixed.incidentTypeFor("runtime_only")).isEqualTo(IncidentType.UNTRUSTED_TOWER)
    }

    @Test
    fun `signals or the full shorthand pair must be present`() {
        assertThat(pathsOf(without(IDENTITY_REQUEST, "signals"))).contains("signals")
        assertThat(pathsOf(replaced(IDENTITY_REQUEST, "signals", "signals: []"))).contains("signals")
        assertThat(pathsOf(without(AnalyzerSamples.CONSISTENCY, "incident_type"))).contains("incident_type")
        assertThat(pathsOf(without(AnalyzerSamples.CONSISTENCY, "signal_class"))).contains("signal_class")
    }

    @Test
    fun `a signals entry that no emit uses is an error for a data-only analyzer`() {
        val yaml = replaced(
            IDENTITY_REQUEST,
            "signals",
            """
            signals:
              - { key: imsi_before_security, raw: HIGH, incident_type: SIM_ID_REQUESTED }
              - { key: imsi_before_securty, raw: HIGH, incident_type: SIM_ID_REQUESTED }
            """,
        )
        assertThat(pathsOf(yaml)).contains("signals[1].key")
    }

    // Round trip

    @Test
    fun `encode and decode give an equal descriptor`() {
        for (sample in listOf(IDENTITY_REQUEST, AnalyzerSamples.SIGNATURE, AnalyzerSamples.RATE, AnalyzerSamples.CONSISTENCY)) {
            val d = AnalyzerDescriptorYaml.decode(sample)
            val text = AnalyzerDescriptorYaml.encode(d)
            assertThat(AnalyzerDescriptorYaml.decode(text)).isEqualTo(d)
            assertThat(text).doesNotContain(": null")
        }
    }

    @Test
    fun `malformed YAML is an error, not a crash`() {
        assertThat(problemsOf("")).isNotEmpty()
        assertThat(problemsOf("id: [unclosed")).isNotEmpty()
        assertThat(problemsOf("- a\n- b")).isNotEmpty()
    }
}
