package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.runtime.compile.CompileFixtures
import dev.nightjar.mast.detection.runtime.compile.SequenceState
import dev.nightjar.mast.detection.runtime.compile.TestContext
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertFailsWith

class SimPipelineTest {

    // The finding record.

    @Test
    fun `a sequence finding has every field filled`() {
        val p = pipeline(listOf(Analyzers.identity))
        p.onEvents(listOf(registration(seq = 1, tsNs = SECOND)))
        val finding = p.onEvents(listOf(identityRequest(seq = 2, tsNs = 2 * SECOND))).findings.single()
        assertThat(finding.analyzerId).isEqualTo("identity_request_sequence")
        assertThat(finding.analyzerVersion).isEqualTo(5)
        assertThat(finding.reason).isEqualTo("imsi_before_security")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(finding.signalKey).isEqualTo("identity_request_sequence.imsi_before_security")
        assertThat(finding.phenomenon).isEqualTo("identity_request_sequence.imsi_before_security")
        assertThat(finding.tags).isEmpty()
        assertThat(finding.sim).isEqualTo(SIM_0)
        assertThat(finding.cellKey).isNull()
        assertThat(finding.clusterKey).isEqualTo(Finding.NO_CLUSTER)
        assertThat(finding.tsElapsedNs).isEqualTo(2 * SECOND)
        assertThat(finding.tsEpochMs).isEqualTo(BASE_WALL_MS + 2_000)
        assertThat(finding.evidenceSeqs).containsExactly(1L, 2L).inOrder()
        assertThat(finding.gatesEvaluated).isEmpty()
        assertThat(finding.rateBased).isFalse()
        assertThat(finding.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
    }

    @Test
    fun `a signature finding lists its one event`() {
        val p = pipeline(listOf(Analyzers.nullCipher))
        val finding = p.onEvents(listOf(securityMode(seq = 7, tsNs = SECOND))).findings.single()
        assertThat(finding.reason).isEqualTo("null_cipher_selected")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        assertThat(finding.incidentType).isEqualTo(IncidentType.ENCRYPTION_OFF)
        assertThat(finding.evidenceSeqs).containsExactly(7L)
    }

    @Test
    fun `the cell comes from the SIM context and gives the cluster key`() {
        val contexts = ScriptedContexts(simContext = simContext())
        val finding = pipeline(listOf(Analyzers.nullCipher), contexts = contexts)
            .onEvents(listOf(securityMode(seq = 1, tsNs = SECOND))).findings.single()
        assertThat(finding.cellKey).isEqualTo(TEST_CELL)
        assertThat(finding.clusterKey).isEqualTo("lte:001-01:1:256")
    }

    @Test
    fun `the finding confidence is the lowest confidence of its evidence`() {
        val p = pipeline(listOf(Analyzers.identity))
        p.onEvents(listOf(registration(seq = 1, tsNs = SECOND, confidence = Confidence.CONFIDENCE_MEDIUM)))
        val finding = p.onEvents(listOf(identityRequest(seq = 2, tsNs = 2 * SECOND))).findings.single()
        assertThat(finding.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
    }

    @Test
    fun `an unknown evidence confidence counts as low`() {
        val evidence = listOf(
            EvidenceRef(1, Confidence.CONFIDENCE_HIGH),
            EvidenceRef(2, Confidence.CONFIDENCE_UNSPECIFIED),
        )
        assertThat(FindingFactory.lowestConfidence(evidence)).isEqualTo(Confidence.CONFIDENCE_LOW)
    }

    // Minimum confidence and context events.

    @Test
    fun `an event below the minimum confidence does not reach the analyzer and is counted`() {
        val p = pipeline(listOf(Analyzers.nullCipher))
        val medium = securityMode(1, SECOND, confidence = Confidence.CONFIDENCE_MEDIUM)
        val unknown = securityMode(2, 2 * SECOND, confidence = Confidence.CONFIDENCE_UNSPECIFIED)
        assertThat(p.onEvents(listOf(medium, unknown)).findings).isEmpty()
        assertThat(p.stats().analyzers.single().belowConfidence).isEqualTo(2)
        val high = securityMode(3, 3 * SECOND, confidence = Confidence.CONFIDENCE_HIGH)
        assertThat(p.onEvents(listOf(high)).findings).hasSize(1)
        assertThat(p.stats().analyzers.single().belowConfidence).isEqualTo(2)
    }

    @Test
    fun `context events reach the analyzer whatever their confidence`() {
        val analyzer = ScriptedKotlinAnalyzer()
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer, Analyzers.CONTEXT_YAML)),
            contexts = ScriptedContexts(simContext = simContext()),
        )
        p.onEvents(
            listOf(
                netTypeChanged(1, SECOND, Confidence.CONFIDENCE_UNSPECIFIED),
                enforcement(2, 2 * SECOND, Confidence.CONFIDENCE_LOW),
                servingCellWith(4, 4 * SECOND, Confidence.CONFIDENCE_MEDIUM),
                servingCellWith(5, 5 * SECOND, Confidence.CONFIDENCE_UNSPECIFIED),
                servingCellWith(6, 6 * SECOND, Confidence.CONFIDENCE_HIGH),
            ),
        )
        assertThat(analyzer.events).isEqualTo(3)
        assertThat(p.stats().analyzers.single().belowConfidence).isEqualTo(2)
    }

    @Test
    fun `a throttled analyzer gets the same confidence filter before its queue`() {
        val analyzer = ScriptedKotlinAnalyzer()
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer, Analyzers.CONTEXT_YAML)),
            contexts = ScriptedContexts(simContext = simContext()),
            cpu = StepCpuClock(perReadNs = 20 * MS),
        )
        // Three slow batches move the analyzer to the throttled lane.
        (1L..3L).forEach { p.onEvents(listOf(servingCellWith(it, it * SECOND, Confidence.CONFIDENCE_HIGH))) }
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.THROTTLED)
        p.onEvents(
            listOf(
                servingCellWith(4, 4 * SECOND, Confidence.CONFIDENCE_LOW),
                netTypeChanged(5, 5 * SECOND, Confidence.CONFIDENCE_UNSPECIFIED),
            ),
        )
        val stats = p.stats().analyzers.single()
        assertThat(stats.belowConfidence).isEqualTo(1)
        assertThat(stats.throttledDropped).isEqualTo(0)
        assertThat(analyzer.events).isEqualTo(4)
    }

    @Test
    fun `gate results keep only the descriptor gates, one per gate`() {
        val checker = GateChecker { _, _, _ ->
            listOf(
                GateResult(GateId.ROAMING_FOREIGN_PLMN, fired = false, explanationKey = "gate_roaming", emptyMap()),
                GateResult(GateId.ROAMING_FOREIGN_PLMN, fired = true, explanationKey = "gate_roaming", emptyMap()),
                GateResult(GateId.FAMILIAR_AREA, fired = true, explanationKey = "gate_familiar", evidence = emptyMap()),
            )
        }
        val p = pipeline(listOf(Analyzers.nullCipher), factory = FindingFactory(gates = checker))
        val finding = p.onEvents(listOf(securityMode(1, SECOND))).findings.single()
        assertThat(finding.gatesEvaluated.map { it.id to it.fired }).containsExactly(GateId.ROAMING_FOREIGN_PLMN to false)
    }

    @Test
    fun `a gate checker or a label source that throws gives unknown gates and the ID names`() {
        val factory = FindingFactory(
            labels = FindingLabels { _, _ -> throw IllegalStateException("synthetic") },
            gates = GateChecker { _, _, _ -> throw IllegalStateException("synthetic") },
        )
        val p = pipeline(listOf(Analyzers.nullCipher), factory = factory)
        val finding = p.onEvents(listOf(securityMode(1, SECOND))).findings.single()
        val gates = finding.gatesEvaluated
        assertThat(gates.map { it.id }).containsExactlyElementsIn(Analyzers.nullCipher.descriptor.gates.distinct())
        assertThat(gates.map { it.explanationKey }.toSet()).containsExactly(FindingFactory.GATE_UNKNOWN_KEY)
        assertThat(finding.signalKey).isEqualTo("null_cipher.null_cipher_selected")
    }

    @Test
    fun `labels from the correlation data name the phenomenon`() {
        val labels = FindingLabels { _, reason ->
            if (reason == "null_cipher_selected") FindingLabel("null_cipher", "cipher.null", listOf("cipher")) else null
        }
        val finding = pipeline(listOf(Analyzers.nullCipher), factory = FindingFactory(labels = labels))
            .onEvents(listOf(securityMode(1, SECOND))).findings.single()
        assertThat(finding.phenomenon).isEqualTo("cipher.null")
        assertThat(finding.tags).containsExactly("cipher")
    }

    // Order.

    @Test
    fun `findings come in event order, then analyzer ID order`() {
        val yaml = CompileFixtures.replaceLine(CompileFixtures.SIGNATURE, "id:", "id: a_cipher_check")
        val second = CompileFixtures.compiled(yaml)
        val p = pipeline(listOf(Analyzers.nullCipher, second))
        val findings = p.onEvents(listOf(securityMode(1, SECOND), securityMode(2, 2 * SECOND))).findings
        assertThat(findings.map { "${it.analyzerId}/${it.evidenceSeqs.single()}" }).containsExactly(
            "a_cipher_check/1",
            "null_cipher/1",
            "a_cipher_check/2",
            "null_cipher/2",
        ).inOrder()
    }

    @Test
    fun `an event of an unknown type is counted and changes nothing`() {
        val p = pipeline(listOf(Analyzers.nullCipher))
        assertThat(p.onEvents(listOf(unknownBody(1, SECOND))).isEmpty).isTrue()
        assertThat(p.stats().unknownEventTypes).isEqualTo(1)
    }

    // Budgets.

    @Test
    fun `the budget is the descriptor budget held between 1 ms and the limit`() {
        val config = SchedulerConfig()
        assertThat(config.budgetNs(2)).isEqualTo(2 * MS)
        assertThat(config.budgetNs(100)).isEqualTo(10 * MS)
        assertThat(config.budgetNs(0)).isEqualTo(1 * MS)
    }

    @Test
    fun `three overruns within 60 s move the analyzer to its throttled lane`() {
        val p = pipeline(listOf(Analyzers.nullCipher), cpu = StepCpuClock(perReadNs = 3 * MS))
        repeat(2) { p.onEvents(listOf(securityMode(it.toLong(), it * SECOND))) }
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.INLINE)
        p.onEvents(listOf(securityMode(3, 3 * SECOND)))
        val stats = p.stats().analyzers.single()
        assertThat(stats.mode).isEqualTo(AnalyzerMode.THROTTLED)
        assertThat(stats.overruns).isEqualTo(3)
        // A throttled analyzer still sees its events, after the inline work.
        val throttled = p.onEvents(listOf(securityMode(4, 4 * SECOND))).findings
        assertThat(throttled.map { it.evidenceSeqs }).containsExactly(listOf(4L))
    }

    @Test
    fun `overruns more than 60 s apart do not throttle`() {
        val clock = TestClock()
        val p = pipeline(listOf(Analyzers.nullCipher), clock = clock, cpu = StepCpuClock(perReadNs = 3 * MS))
        repeat(5) {
            p.onEvents(listOf(securityMode(it.toLong(), it * SECOND)))
            clock.nowNs += 61 * SECOND
        }
        val stats = p.stats().analyzers.single()
        assertThat(stats.mode).isEqualTo(AnalyzerMode.INLINE)
        assertThat(stats.overruns).isEqualTo(5)
    }

    @Test
    fun `the budget counts the whole batch, not one step`() {
        val p = pipeline(listOf(Analyzers.nullCipher), cpu = StepCpuClock(perReadNs = 1 * MS))
        p.onEvents(listOf(securityMode(1, SECOND)))
        assertThat(p.stats().analyzers.single().overruns).isEqualTo(0)
        p.onEvents(listOf(securityMode(2, 2 * SECOND), securityMode(3, 3 * SECOND), securityMode(4, 4 * SECOND)))
        assertThat(p.stats().analyzers.single().overruns).isEqualTo(1)
    }

    @Test
    fun `a batch exactly at the budget is not an overrun`() {
        val p = pipeline(listOf(Analyzers.nullCipher), cpu = StepCpuClock(perReadNs = 2 * MS))
        p.onEvents(listOf(securityMode(1, SECOND)))
        assertThat(p.stats().analyzers.single().overruns).isEqualTo(0)
    }

    @Test
    fun `without a thread CPU clock the elapsed time counts`() {
        val clock = object : MonotonicClock {
            var now = 0L

            // Each read moves 5 ms forward, so a step takes 5 ms of elapsed time.
            override fun elapsedNanos(): Long {
                now += 5 * MS
                return now
            }
        }
        val p = pipeline(listOf(Analyzers.nullCipher), clock = clock, cpu = StepCpuClock(fixed = -1L))
        p.onEvents(listOf(securityMode(1, SECOND)))
        assertThat(p.stats().analyzers.single().overruns).isEqualTo(1)
    }

    @Test
    fun `a full throttled queue drops its backlog, resets and degrades, and the empty queue ends the fault`() {
        val config = SchedulerConfig(overrunLimit = 1, throttledQueueCapacity = 2, throttledStepsPerBatch = 1)
        val p = pipeline(listOf(Analyzers.nullCipher), config = config, cpu = StepCpuClock(perReadNs = 3 * MS))
        p.onEvents(listOf(securityMode(1, SECOND)))
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.THROTTLED)

        // Events 2 and 3 fill the queue. Event 4 overflows it: the backlog and event 4 are dropped.
        // Event 5 is queued and runs in the throttled share. The queue is empty then, so the fault ends.
        val out = p.onEvents((2L..5L).map { securityMode(it, it * SECOND) })
        val stats = p.stats().analyzers.single()
        assertThat(stats.mode).isEqualTo(AnalyzerMode.THROTTLED)
        assertThat(stats.throttledDropped).isEqualTo(3)
        assertThat(out.findings.map { it.evidenceSeqs.single() }).containsExactly(5L)
        assertThat(out.health).hasSize(2)
        val degraded = out.health[0]
        assertThat(degraded.source).isEqualTo(Source.SOURCE_APP)
        assertThat(degraded.backend).isEqualTo("app")
        assertThat(degraded.sim).isEqualTo(0)
        assertThat(degraded.pipeline_health?.component).isEqualTo(PipelineHealth.Component.COMPONENT_ANALYZER)
        assertThat(degraded.pipeline_health?.component_id).isEqualTo("null_cipher")
        assertThat(degraded.pipeline_health?.state).isEqualTo(PipelineHealth.State.STATE_DEGRADED)
        assertThat(degraded.pipeline_health?.detail_code).isEqualTo(SimPipeline.DETAIL_QUEUE_FULL)
        val recovered = out.health[1]
        assertThat(recovered.pipeline_health?.component_id).isEqualTo("null_cipher")
        assertThat(recovered.pipeline_health?.state).isEqualTo(PipelineHealth.State.STATE_OK)
        assertThat(recovered.pipeline_health?.detail_code).isEqualTo(SimPipeline.DETAIL_QUEUE_DRAINED)

        // A second overflow is a new fault: it makes its own pair of health events.
        val again = p.onEvents((6L..9L).map { securityMode(it, it * SECOND) })
        assertThat(again.health.map { it.pipeline_health?.state })
            .containsExactly(PipelineHealth.State.STATE_DEGRADED, PipelineHealth.State.STATE_OK).inOrder()
        assertThat(p.stats().analyzers.single().throttledDropped).isEqualTo(6)
    }

    @Test
    fun `an analyzer stays degraded while its queue holds events and recovers when the queue is empty`() {
        val config = SchedulerConfig(overrunLimit = 1, throttledQueueCapacity = 3, throttledStepsPerBatch = 1)
        val p = pipeline(listOf(Analyzers.nullCipher), config = config, cpu = StepCpuClock(perReadNs = 3 * MS))
        p.onEvents(listOf(securityMode(1, SECOND)))

        // Events 2, 3 and 4 fill the queue, event 5 overflows it, events 6 and 7 are queued again.
        // One throttled step runs event 6, so event 7 still waits.
        val first = p.onEvents((2L..7L).map { securityMode(it, it * SECOND) })
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.DEGRADED)
        assertThat(p.stats().analyzers.single().throttledQueued).isEqualTo(1)
        assertThat(first.health.single().pipeline_health?.state).isEqualTo(PipelineHealth.State.STATE_DEGRADED)

        val second = p.runThrottled(1)
        assertThat(second.findings.map { it.evidenceSeqs.single() }).containsExactly(7L)
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.THROTTLED)
        val health = second.health.single().pipeline_health
        assertThat(health?.state).isEqualTo(PipelineHealth.State.STATE_OK)
        assertThat(health?.detail_code).isEqualTo(SimPipeline.DETAIL_QUEUE_DRAINED)

        // Nothing more to report: the fault ended one time.
        assertThat(p.runThrottled(1).health).isEmpty()
    }

    @Test
    fun `a full throttled queue resets a sequence so it never continues over a gap`() {
        val config = SchedulerConfig(overrunLimit = 1, throttledQueueCapacity = 1, throttledStepsPerBatch = 1)
        val p = pipeline(listOf(Analyzers.identity), config = config, cpu = StepCpuClock(perReadNs = 3 * MS))
        p.onEvents(listOf(registration(1, SECOND)))
        assertThat(p.exportStates()["identity_request_sequence"]).isNotNull()
        // Two events in one batch: the second overflows the queue of one.
        p.onEvents(listOf(identityRequest(2, 2 * SECOND), identityRequest(3, 3 * SECOND)))
        assertThat(p.exportStates()).doesNotContainKey("identity_request_sequence")
    }

    @Test
    fun `a throttled analyzer gets no tick while events wait in its queue`() {
        // The analyzer has work for a tick from 5 s on, so it has a deadline.
        val analyzer = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            when {
                event != null -> AnalyzerStep(state)
                nowNs >= 5 * SECOND -> AnalyzerStep(byteArrayOf(9))
                else -> AnalyzerStep(state)
            }
        }
        analyzer.deadline = { state, _ -> if (state[0] == 9.toByte()) null else 5 * SECOND }
        val config = SchedulerConfig(overrunLimit = 1, throttledStepsPerBatch = 1)
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer)),
            config = config,
            contexts = ScriptedContexts(simContext = simContext()),
            cpu = StepCpuClock(perReadNs = 20 * MS),
        )
        p.onEvents(listOf(servingCell(1, SECOND)))
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.THROTTLED)
        // Three events, one throttled step per batch: two still wait.
        p.onEvents(listOf(servingCell(2, 2 * SECOND), servingCell(3, 3 * SECOND), servingCell(4, 4 * SECOND)))
        assertThat(p.hasThrottledWork()).isTrue()
        p.onTick(7 * SECOND)
        assertThat(analyzer.tickTimes).doesNotContain(7 * SECOND)
        while (p.hasThrottledWork()) p.runThrottled(8)
        p.onTick(8 * SECOND)
        assertThat(analyzer.tickTimes).contains(8 * SECOND)
        assertThat(analyzer.events).isEqualTo(4)
    }

    @Test
    fun `a restored state with no SIM context keeps no deadline that is due`() {
        val analyzer = ScriptedKotlinAnalyzer { _, _, state, _ -> AnalyzerStep(state) }
        analyzer.deadline = { _, _ -> 1L }
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = ScriptedContexts(simContext = null))
        p.importStates(mapOf("cloned_cell" to AnalyzerState.Kotlin(byteArrayOf(1), emptyList())))
        // The state is due at once, but no tick can run it without a SIM context.
        p.onTick(10 * SECOND)
        assertThat(p.nextDeadlineNs()).isNull()
        // The restored state stays for the first step that has a context.
        assertThat((p.exportStates()["cloned_cell"] as AnalyzerState.Kotlin).bytes.toList()).containsExactly(1.toByte())
    }

    @Test
    fun `a tick that leaves the deadline in the past does not ask for it again`() {
        val analyzer = ScriptedKotlinAnalyzer { _, _, state, _ -> AnalyzerStep(state) }
        analyzer.deadline = { _, _ -> 1L }
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = ScriptedContexts(simContext = simContext()))
        p.onEvents(listOf(servingCell(1, SECOND)))
        p.onTick(10 * SECOND)
        assertThat(p.nextDeadlineNs()).isNull()
    }

    // Failures.

    @Test
    fun `a step that throws keeps the old state and makes no finding`() {
        var calls = 0
        val analyzer = ScriptedKotlinAnalyzer { _, _, state, _ ->
            calls++
            if (calls == 2) throw IllegalStateException("synthetic failure")
            AnalyzerStep(byteArrayOf((state[0] + 1).toByte()))
        }
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = ScriptedContexts(simContext = simContext()))
        p.onEvents((1L..3L).map { servingCell(it, it * SECOND) })
        val state = p.exportStates()["cloned_cell"] as AnalyzerState.Kotlin
        assertThat(state.bytes.toList()).containsExactly(2.toByte())
        assertThat(p.stats().analyzers.single().failures).isEqualTo(1)
    }

    @Test
    fun `after five failed steps the analyzer is disabled on this SIM and one health event is made`() {
        val analyzer = ScriptedKotlinAnalyzer { _, _, _, _ -> throw NotImplementedError("synthetic") }
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = ScriptedContexts(simContext = simContext()))
        val out = p.onEvents((1L..7L).map { servingCell(it, it * SECOND) })
        assertThat(analyzer.events).isEqualTo(5)
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.DISABLED)
        assertThat(out.health.single().pipeline_health?.state).isEqualTo(PipelineHealth.State.STATE_DISABLED)
        assertThat(out.health.single().pipeline_health?.detail_code).isEqualTo(SimPipeline.DETAIL_FAILURES)
        p.onTick(60 * SECOND)
        assertThat(analyzer.tickTimes).doesNotContain(60 * SECOND)
        assertThat(p.nextDeadlineNs()).isNull()
    }

    @Test
    fun `a Kotlin analyzer finding gets the descriptor ID, version and the lane SIM`() {
        val analyzer = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            AnalyzerStep(state, listOf(kotlinFinding(sim = SIM_1, atNs = nowNs, seq = event?.seq ?: 0L)))
        }
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = ScriptedContexts(simContext = simContext()))
        val finding = p.onEvents(listOf(servingCell(9, SECOND))).findings.single()
        assertThat(finding.analyzerId).isEqualTo("cloned_cell")
        assertThat(finding.analyzerVersion).isEqualTo(2)
        assertThat(finding.sim).isEqualTo(SIM_0)
        assertThat(finding.evidenceSeqs).containsExactly(9L)
    }

    @Test
    fun `a Kotlin finding that the analyzer labels device-wide keeps the device label`() {
        val analyzer = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            AnalyzerStep(state, listOf(kotlinFinding(sim = SimSlot.DEVICE, atNs = nowNs, seq = event?.seq ?: 0L)))
        }
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = ScriptedContexts(simContext = simContext()))
        val finding = p.onEvents(listOf(servingCell(9, SECOND))).findings.single()
        assertThat(finding.sim).isEqualTo(SimSlot.DEVICE)
        assertThat(finding.analyzerId).isEqualTo("cloned_cell")
    }

    @Test
    fun `a state-only copy of a device-wide event skips a reporting analyzer and feeds a state analyzer`() {
        val state = ScriptedKotlinAnalyzer()
        val reporter = ReportingScriptedAnalyzer()
        val onlyState = pipeline(
            listOf(Analyzers.kotlin(state, Analyzers.MODEM_CRASH_YAML)),
            contexts = ScriptedContexts(simContext = simContext()),
            deviceEventsKotlinOnly = true,
        )
        val onlyReporter = pipeline(
            listOf(Analyzers.kotlin(reporter, Analyzers.MODEM_CRASH_YAML)),
            contexts = ScriptedContexts(simContext = simContext()),
            deviceEventsKotlinOnly = true,
        )
        val crash = modemCrash(5, SECOND)

        onlyState.onEvents(listOf(crash), stateOnly = setOf(crash.seq))
        onlyReporter.onEvents(listOf(crash), stateOnly = setOf(crash.seq))
        assertThat(state.events).isEqualTo(1)
        assertThat(reporter.events).isEqualTo(0)

        // The reporting lane gets the same event as a normal event: the reporter runs.
        onlyReporter.onEvents(listOf(crash))
        assertThat(reporter.events).isEqualTo(1)
    }

    @Test
    fun `a Kotlin finding gets its signal class and incident type from the descriptor`() {
        val analyzer = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            AnalyzerStep(state, listOf(kotlinFinding(sim = SIM_0, atNs = nowNs, seq = event?.seq ?: 0L)))
        }
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer, Analyzers.SIGNALS_YAML)),
            contexts = ScriptedContexts(simContext = simContext()),
        )
        val finding = p.onEvents(listOf(servingCell(1, SECOND))).findings.single()
        // The analyzer said MEDIUM and untrusted tower. The descriptor says weak and informational.
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
    }

    @Test
    fun `a Kotlin finding whose reason has no incident type is dropped and counted`() {
        val analyzer = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            val seq = event?.seq ?: 0L
            AnalyzerStep(
                state,
                listOf(
                    kotlinFinding(sim = SIM_0, atNs = nowNs, seq = seq, reason = "not_in_signals"),
                    kotlinFinding(sim = SIM_0, atNs = nowNs, seq = seq),
                ),
            )
        }
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer, Analyzers.SIGNALS_YAML)),
            contexts = ScriptedContexts(simContext = simContext()),
        )
        val findings = p.onEvents(listOf(servingCell(1, SECOND))).findings
        assertThat(findings.map { it.reason }).containsExactly("clone_seen")
        val stats = p.stats().analyzers.single()
        assertThat(stats.droppedEmissions).isEqualTo(1)
        assertThat(stats.findings).isEqualTo(1)
    }

    // Quiet during an emergency call.

    private fun quietYaml(vararg signals: String): String = CompileFixtures.replaceLine(
        CompileFixtures.replaceLine(
            CompileFixtures.replaceLine(
                Analyzers.KOTLIN_YAML,
                "signal_class:",
                "signals: [${signals.joinToString(", ")}]",
            ),
            "incident_type:",
            "# No shorthand incident type.",
        ),
        "min_confidence:",
        "min_confidence: LOW\nquiet_during_emergency_call: true",
    )

    private fun reasonAnalyzer(vararg reasons: String) = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
        AnalyzerStep(
            byteArrayOf(((state.firstOrNull() ?: 0.toByte()) + 1).toByte()),
            reasons.map { kotlinFinding(sim = SIM_0, atNs = nowNs, seq = event?.seq ?: 0L, reason = it) },
        )
    }

    @Test
    fun `a quiet analyzer makes no finding during an emergency call but its state still moves on`() {
        val analyzer = reasonAnalyzer("clone_seen")
        val call = TestCallContext()
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer, quietYaml("{ key: clone_seen, raw: LOW, class: WEAK, incident_type: UNTRUSTED_TOWER }"))),
            contexts = ScriptedContexts(simContext = simContext()),
            callContext = call,
        )

        call.set(CallActivity.EMERGENCY_CALL)
        assertThat(p.onEvents(listOf(servingCell(1, SECOND))).findings).isEmpty()
        assertThat(analyzer.events).isEqualTo(1)
        val quiet = p.stats().analyzers.single()
        assertThat(quiet.droppedEmissions).isEqualTo(1)
        assertThat(quiet.findings).isEqualTo(0)

        // The call ends: the next finding comes through.
        call.set(CallActivity.IDLE)
        assertThat(p.onEvents(listOf(servingCell(2, 2 * SECOND))).findings.map { it.reason }).containsExactly("clone_seen")
        assertThat(analyzer.events).isEqualTo(2)
    }

    @Test
    fun `the analyzer sees the call state of the call context in its SIM context`() {
        val seen = mutableListOf<CallActivity>()
        val analyzer = ScriptedKotlinAnalyzer { _, ctx, state, _ ->
            seen += ctx.callActivity
            AnalyzerStep(state)
        }
        val call = TestCallContext()
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer, Analyzers.SIGNALS_YAML)),
            contexts = ScriptedContexts(simContext = simContext()),
            callContext = call,
        )
        p.onEvents(listOf(servingCell(1, SECOND)))
        call.set(CallActivity.CALL)
        p.onEvents(listOf(servingCell(2, 2 * SECOND)))
        call.set(CallActivity.EMERGENCY_CALL)
        p.onEvents(listOf(servingCell(3, 3 * SECOND)))
        assertThat(seen).containsExactly(CallActivity.IDLE, CallActivity.CALL, CallActivity.EMERGENCY_CALL).inOrder()
    }

    @Test
    fun `a signal that is quiet during a call makes no finding in an ordinary call or an emergency call`() {
        val analyzer = reasonAnalyzer("clone_seen")
        val call = TestCallContext()
        val p = pipeline(
            listOf(
                Analyzers.kotlin(
                    analyzer,
                    quietYaml("{ key: clone_seen, raw: LOW, class: WEAK, incident_type: UNTRUSTED_TOWER, quiet_during_call: true }"),
                ),
            ),
            contexts = ScriptedContexts(simContext = simContext()),
            callContext = call,
        )

        call.set(CallActivity.CALL)
        assertThat(p.onEvents(listOf(servingCell(1, SECOND))).findings).isEmpty()
        call.set(CallActivity.EMERGENCY_CALL)
        assertThat(p.onEvents(listOf(servingCell(2, 2 * SECOND))).findings).isEmpty()
        assertThat(analyzer.events).isEqualTo(2)

        // The call ends: the next finding is judged as usual.
        call.set(CallActivity.IDLE)
        assertThat(p.onEvents(listOf(servingCell(3, 3 * SECOND))).findings.map { it.reason }).containsExactly("clone_seen")
    }

    @Test
    fun `an ordinary call does not quiet an analyzer`() {
        val call = TestCallContext(CallActivity.CALL)
        val p = pipeline(
            listOf(
                Analyzers.kotlin(
                    reasonAnalyzer("clone_seen"),
                    quietYaml("{ key: clone_seen, raw: LOW, class: WEAK, incident_type: UNTRUSTED_TOWER }"),
                ),
            ),
            contexts = ScriptedContexts(simContext = simContext()),
            callContext = call,
        )
        assertThat(p.onEvents(listOf(servingCell(1, SECOND))).findings).hasSize(1)
    }

    @Test
    fun `an analyzer that is not quiet keeps its findings during an emergency call`() {
        val p = pipeline(
            listOf(Analyzers.kotlin(reasonAnalyzer("clone_seen"), Analyzers.SIGNALS_YAML)),
            contexts = ScriptedContexts(simContext = simContext()),
            callContext = TestCallContext(CallActivity.EMERGENCY_CALL),
        )
        assertThat(p.onEvents(listOf(servingCell(1, SECOND))).findings).hasSize(1)
    }

    @Test
    fun `a signal can override the quiet flag of its analyzer for one reason`() {
        val p = pipeline(
            listOf(
                Analyzers.kotlin(
                    reasonAnalyzer("clone_seen", "clone_warning"),
                    quietYaml(
                        "{ key: clone_seen, raw: LOW, class: WEAK, incident_type: UNTRUSTED_TOWER, quiet_during_emergency_call: false }",
                        "{ key: clone_warning, raw: LOW, class: WEAK, incident_type: UNTRUSTED_TOWER }",
                    ),
                ),
            ),
            contexts = ScriptedContexts(simContext = simContext()),
            callContext = TestCallContext(CallActivity.EMERGENCY_CALL),
        )
        val made = p.onEvents(listOf(servingCell(1, SECOND))).findings
        assertThat(made.map { it.reason }).containsExactly("clone_seen")
        val stats = p.stats().analyzers.single()
        assertThat(stats.droppedEmissions).isEqualTo(1)
        assertThat(stats.findings).isEqualTo(1)
    }

    @Test
    fun `a quiet analyzer on the throttled lane makes no finding during an emergency call`() {
        val analyzer = reasonAnalyzer("clone_seen")
        val call = TestCallContext(CallActivity.EMERGENCY_CALL)
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer, quietYaml("{ key: clone_seen, raw: LOW, class: WEAK, incident_type: UNTRUSTED_TOWER }"))),
            contexts = ScriptedContexts(simContext = simContext()),
            cpu = StepCpuClock(perReadNs = 20 * MS),
            callContext = call,
        )
        // Three slow batches in an emergency call move the analyzer to the throttled lane.
        (1L..3L).forEach { p.onEvents(listOf(servingCell(it, it * SECOND))) }
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.THROTTLED)
        assertThat(p.stats().analyzers.single().findings).isEqualTo(0)
    }

    @Test
    fun `a Kotlin finding gets its gate results from the gate checker, not from the analyzer`() {
        val analyzer = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            val own = kotlinFinding(sim = SIM_0, atNs = nowNs, seq = event?.seq ?: 0L).copy(
                gatesEvaluated = listOf(
                    GateResult(GateId.ROAMING_FOREIGN_PLMN, fired = true, explanationKey = "own", evidence = emptyMap()),
                ),
            )
            AnalyzerStep(state, listOf(own))
        }
        val checker = GateChecker { _, _, _ ->
            listOf(GateResult(GateId.FAMILIAR_AREA, fired = false, explanationKey = "gate_familiar", emptyMap()))
        }
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer)),
            contexts = ScriptedContexts(simContext = simContext()),
            factory = FindingFactory(gates = checker),
        )
        val finding = p.onEvents(listOf(servingCell(1, SECOND))).findings.single()
        assertThat(finding.gatesEvaluated.map { it.id to it.fired }).containsExactly(GateId.FAMILIAR_AREA to false)
        assertThat(p.stats().gateCheckFailures).isEqualTo(0)
    }

    @Test
    fun `a gate checker that throws is counted in the lane counters`() {
        val analyzer = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            AnalyzerStep(state, listOf(kotlinFinding(sim = SIM_0, atNs = nowNs, seq = event?.seq ?: 0L)))
        }
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer), Analyzers.nullCipher),
            contexts = ScriptedContexts(simContext = simContext()),
            factory = FindingFactory(gates = GateChecker { _, _, _ -> throw IllegalStateException("synthetic") }),
        )
        val out = p.onEvents(listOf(servingCell(1, SECOND), securityMode(2, 2 * SECOND)))
        // The Kotlin descriptor has a gate, the null cipher descriptor has gates too: both checks threw.
        assertThat(out.findings).hasSize(2)
        val kotlinGates = out.findings.single { it.analyzerId == "cloned_cell" }.gatesEvaluated
        assertThat(kotlinGates.map { it.id to it.explanationKey })
            .containsExactly(GateId.FAMILIAR_AREA to FindingFactory.GATE_UNKNOWN_KEY)
        assertThat(p.stats().gateCheckFailures).isEqualTo(2)
    }

    @Test
    fun `a Kotlin analyzer that loses its SIM context after it ran starts again, one time`() {
        val analyzer = ScriptedKotlinAnalyzer()
        val contexts = ScriptedContexts(simContext = simContext())
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = contexts)
        p.onEvents(listOf(servingCell(1, SECOND), servingCell(2, 2 * SECOND)))
        assertThat((p.exportStates()["cloned_cell"] as AnalyzerState.Kotlin).bytes.toList()).containsExactly(2.toByte())
        contexts.simContext = null
        p.onEvents(listOf(servingCell(3, 3 * SECOND), servingCell(4, 4 * SECOND)))
        val stats = p.stats().analyzers.single()
        assertThat(stats.skippedNoContext).isEqualTo(2)
        assertThat(stats.contextResets).isEqualTo(1)
        assertThat(p.exportStates()).doesNotContainKey("cloned_cell")
        contexts.simContext = simContext()
        p.onEvents(listOf(servingCell(5, 5 * SECOND)))
        assertThat((p.exportStates()["cloned_cell"] as AnalyzerState.Kotlin).bytes.toList()).containsExactly(1.toByte())
    }

    @Test
    fun `a restored Kotlin state survives skips before the analyzer runs on it`() {
        val analyzer = ScriptedKotlinAnalyzer()
        val contexts = ScriptedContexts(simContext = null)
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = contexts)
        p.importStates(mapOf("cloned_cell" to AnalyzerState.Kotlin(byteArrayOf(7), emptyList())))
        p.onEvents(listOf(servingCell(1, SECOND)))
        assertThat(p.stats().analyzers.single().contextResets).isEqualTo(0)
        assertThat((p.exportStates()["cloned_cell"] as AnalyzerState.Kotlin).bytes.toList()).containsExactly(7.toByte())
    }

    // Gaps and lane resets.

    @Test
    fun `a monitoring gap makes every sequence start again`() {
        val p = pipeline(listOf(Analyzers.identity))
        p.onEvents(listOf(registration(1, SECOND), monitoringGap(2, 2 * SECOND)))
        assertThat(p.onEvents(listOf(identityRequest(3, 3 * SECOND))).findings).isEmpty()
        assertThat(p.stats().gapResets).isEqualTo(1)
    }

    @Test
    fun `reset all forgets every state and the throttled queues, and is counted`() {
        val config = SchedulerConfig(overrunLimit = 1, throttledStepsPerBatch = 1)
        val analyzer = ScriptedKotlinAnalyzer()
        val p = pipeline(
            listOf(Analyzers.identity, Analyzers.kotlin(analyzer)),
            config = config,
            contexts = ScriptedContexts(simContext = simContext()),
            cpu = StepCpuClock(perReadNs = 20 * MS),
        )
        // Every analyzer overruns and is throttled. Two cell events wait in the Kotlin queue.
        p.onEvents(listOf(registration(1, SECOND), servingCell(2, SECOND)))
        p.onEvents(listOf(servingCell(3, 2 * SECOND), servingCell(4, 2 * SECOND), servingCell(5, 2 * SECOND)))
        val queued = p.stats().analyzers.single { it.id == "cloned_cell" }.throttledQueued
        assertThat(queued).isGreaterThan(0)
        p.resetAll()
        val stats = p.stats()
        assertThat(stats.laneDropResets).isEqualTo(1)
        assertThat(stats.analyzers.all { it.throttledQueued == 0 }).isTrue()
        assertThat(stats.analyzers.single { it.id == "cloned_cell" }.throttledDropped).isEqualTo(queued.toLong())
        assertThat(p.exportStates()).isEmpty()
    }

    @Test
    fun `reset for forgets only the analyzers that consume a lost type`() {
        val p = pipeline(listOf(Analyzers.identity, Analyzers.nullCipher))
        p.onEvents(listOf(registration(1, SECOND)))
        assertThat(p.exportStates()).containsKey("identity_request_sequence")

        // Serving cell events were lost. The identity machine consumes none of them.
        p.resetFor(setOf(EventTypeNames.nameOf(EventType.CELL_OBSERVED)))
        assertThat(p.exportStates()).containsKey("identity_request_sequence")
        assertThat(p.stats().laneDropResets).isEqualTo(1)

        // Registration events were lost. The identity machine consumes them.
        p.resetFor(setOf(EventTypeNames.nameOf(EventType.REGISTRATION_STATE)))
        assertThat(p.exportStates()).doesNotContainKey("identity_request_sequence")
        assertThat(p.stats().laneDropResets).isEqualTo(2)
    }

    @Test
    fun `an identity machine that lost no event of its types continues after a lost serving cell event`() {
        val p = pipeline(listOf(Analyzers.identity))
        p.onEvents(listOf(registration(1, SECOND)))
        p.resetFor(setOf(EventTypeNames.nameOf(EventType.CELL_OBSERVED)))
        val out = p.onEvents(listOf(identityRequest(3, 3 * SECOND)))
        assertThat(out.findings.map { it.analyzerId }).containsExactly("identity_request_sequence")
    }

    @Test
    fun `an identity machine that lost a security mode event starts again, because it consumes that type`() {
        val p = pipeline(listOf(Analyzers.identity))
        p.onEvents(listOf(registration(1, SECOND)))
        p.resetFor(setOf(EventTypeNames.nameOf(EventType.SECURITY_MODE_OBSERVED)))
        assertThat(p.exportStates()).doesNotContainKey("identity_request_sequence")
        val out = p.onEvents(listOf(identityRequest(3, 3 * SECOND)))
        assertThat(out.findings).isEmpty()
    }

    @Test
    fun `reset for with no lost type resets nothing and is counted`() {
        val p = pipeline(listOf(Analyzers.identity))
        p.onEvents(listOf(registration(1, SECOND)))
        p.resetFor(emptySet())
        assertThat(p.exportStates()).containsKey("identity_request_sequence")
        assertThat(p.stats().laneDropResets).isEqualTo(1)
    }

    @Test
    fun `a SIM lane gives a device-wide event to its Kotlin analyzers only, not to declarative ones`() {
        val kotlin = ScriptedKotlinAnalyzer()
        val p = pipeline(
            listOf(Analyzers.nullCipher, Analyzers.kotlin(kotlin)),
            contexts = ScriptedContexts(simContext = simContext()),
            deviceEventsKotlinOnly = true,
        )
        // The declarative null cipher analyzer handled this event on the device lane.
        val deviceSecurity = p.onEvents(listOf(securityMode(1, SECOND, sim = -1)))
        assertThat(deviceSecurity.findings).isEmpty()
        // The Kotlin analyzer needs a SIM context, so a SIM lane runs it on a device-wide event.
        p.onEvents(listOf(servingCell(2, 2 * SECOND, sim = -1)))
        assertThat(kotlin.events).isEqualTo(1)
        // An event of the SIM itself still reaches the declarative analyzer.
        assertThat(p.onEvents(listOf(securityMode(3, 3 * SECOND, sim = 0))).findings).hasSize(1)
    }

    @Test
    fun `a SIM lane gives a device-wide event to its state machines as a state-only step`() {
        val p = pipeline(listOf(Analyzers.identity), deviceEventsKotlinOnly = true)

        val out = p.onEvents(listOf(securityMode(1, SECOND, sim = -1)))

        // The state machine of this SIM moved with the event, and the device lane owns the findings.
        assertThat(p.stats().analyzers.single().steps).isEqualTo(1)
        assertThat(out.findings).isEmpty()
        assertThat(p.stats().analyzers.single().findings).isEqualTo(0)
    }

    @Test
    fun `a SIM lane skips a device-wide event for a declarative analyzer that is not a state machine`() {
        val p = pipeline(listOf(Analyzers.nullCipher), deviceEventsKotlinOnly = true)

        p.onEvents(listOf(securityMode(1, SECOND, sim = -1)))

        assertThat(p.stats().analyzers.single().steps).isEqualTo(0)
    }

    @Test
    fun `by default a SIM lane gives a device-wide event to every analyzer`() {
        val p = pipeline(listOf(Analyzers.nullCipher), contexts = ScriptedContexts(simContext = simContext()))
        assertThat(p.onEvents(listOf(securityMode(1, SECOND, sim = -1))).findings).hasSize(1)
    }

    @Test
    fun `a device pipeline gives a device-wide event to its declarative analyzers`() {
        val p = pipeline(listOf(Analyzers.nullCipher), sim = SimSlot.DEVICE, deviceEventsKotlinOnly = true)
        val out = p.onEvents(listOf(securityMode(1, SECOND, sim = -1)))
        assertThat(out.findings.map { it.analyzerId }).containsExactly("null_cipher")
        assertThat(out.findings.single().sim).isEqualTo(SimSlot.DEVICE)
    }

    @Test
    fun `a Kotlin analyzer skips a step when no SIM context is known`() {
        val analyzer = ScriptedKotlinAnalyzer()
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = ScriptedContexts(simContext = null))
        p.onEvents(listOf(servingCell(1, SECOND)))
        assertThat(analyzer.events).isEqualTo(0)
        assertThat(p.stats().analyzers.single().skippedNoContext).isEqualTo(1)
    }

    @Test
    fun `a Kotlin analyzer never runs on the device-wide lane`() {
        val analyzer = ScriptedKotlinAnalyzer()
        val p = pipeline(
            listOf(Analyzers.kotlin(analyzer)),
            sim = SimSlot.DEVICE,
            contexts = ScriptedContexts(simContext = simContext()),
        )
        p.onEvents(listOf(servingCell(1, SECOND, sim = -1)))
        assertThat(analyzer.events).isEqualTo(0)
    }

    @Test
    fun `a context read that throws counts as not known`() {
        val analyzer = ScriptedKotlinAnalyzer()
        val contexts = ScriptedContexts(simContext = simContext(), failures = 1)
        val p = pipeline(listOf(Analyzers.kotlin(analyzer)), contexts = contexts)
        p.onEvents(listOf(servingCell(1, SECOND)))
        p.onEvents(listOf(servingCell(2, 2 * SECOND)))
        assertThat(p.stats().contextFailures).isEqualTo(1)
        assertThat(analyzer.events).isEqualTo(1)
    }

    // Timers.

    @Test
    fun `a duration timer fires on a tick at its due time and lists the events of the run`() {
        val timers = CompileFixtures.compiled(CompileFixtures.TIMERS)
        val p = pipeline(listOf(timers))
        val early = p.onEvents((1L..4L).map { registration(it, (it - 1) * SECOND) }).findings
        assertThat(early.map { it.reason }).containsExactly("three_events")
        assertThat(early.single().evidenceSeqs).containsExactly(1L, 2L, 3L, 4L).inOrder()
        val late = p.onEvents(listOf(identityRequest(5, 20 * SECOND))).findings
        assertThat(late.map { it.reason }).containsExactly("late_request")

        assertThat(p.onTick(79 * SECOND).isEmpty).isTrue()
        val watchdog = p.onTick(81 * SECOND).findings.single()
        assertThat(watchdog.reason).isEqualTo("watchdog")
        assertThat(watchdog.tsElapsedNs).isEqualTo(80 * SECOND)
        assertThat(watchdog.tsEpochMs).isEqualTo(BASE_WALL_MS)
        assertThat(watchdog.evidenceSeqs).containsExactly(1L, 2L, 3L, 4L, 5L).inOrder()
    }

    @Test
    fun `evidence is bounded`() {
        val config = SchedulerConfig(maxEvidence = 2)
        // In secured: an IMEI request gives a finding.
        val contexts = ScriptedContexts(guardFor = { TestContext.identity("IMEI") })
        val q = pipeline(listOf(Analyzers.identity), config = config, contexts = contexts)
        q.onEvents(listOf(registration(1, SECOND), securityMode(2, 2 * SECOND)))
        val finding = q.onEvents(listOf(identityRequest(3, 3 * SECOND))).findings.single()
        assertThat(finding.reason).isEqualTo("imei_after_security")
        assertThat(finding.evidenceSeqs).containsExactly(2L, 3L).inOrder()
    }

    // Active set and states.

    @Test
    fun `an analyzer that leaves the active set loses its state and comes back fresh`() {
        val p = pipeline(listOf(Analyzers.identity))
        p.onEvents(listOf(registration(1, SECOND)))
        p.updateActive(emptyList())
        assertThat(p.analyzerIds).isEmpty()
        p.updateActive(listOf(Analyzers.identity))
        // No registration in this run, so an identity request makes no finding.
        assertThat(p.onEvents(listOf(identityRequest(2, 2 * SECOND))).findings).isEmpty()
    }

    @Test
    fun `saved states restore into a new lane and the sequence continues`() {
        val first = pipeline(listOf(Analyzers.identity))
        first.onEvents(listOf(registration(1, SECOND)))
        val saved = first.exportStates()
        assertThat((saved["identity_request_sequence"] as AnalyzerState.Sequence).state)
            .isEqualTo(SequenceState(state = 1, enteredAtNs = SECOND, eventsInState = 0))

        val second = pipeline(listOf(Analyzers.identity))
        assertThat(second.importStates(saved)).containsExactly("identity_request_sequence", true)
        val finding = second.onEvents(listOf(identityRequest(2, 2 * SECOND))).findings.single()
        assertThat(finding.evidenceSeqs).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `a state of another kind or for an unknown ID is not restored`() {
        val p = pipeline(listOf(Analyzers.identity))
        val result = p.importStates(
            mapOf(
                "identity_request_sequence" to AnalyzerState.Kotlin(byteArrayOf(1), emptyList()),
                "no_such_analyzer" to AnalyzerState.Sequence(SequenceState(0, 0, 0), emptyList()),
            ),
        )
        assertThat(result).containsExactly("identity_request_sequence", false, "no_such_analyzer", false)
    }

    @Test
    fun `a bad configuration is refused`() {
        assertFailsWith<IllegalArgumentException> { SchedulerConfig(maxBudgetMs = 0) }
        assertFailsWith<IllegalArgumentException> { SchedulerConfig(overrunLimit = 0) }
        assertFailsWith<IllegalArgumentException> { SchedulerConfig(throttledQueueCapacity = 0) }
        assertFailsWith<IllegalArgumentException> { SchedulerConfig(tickIntervalNs = 1) }
        assertFailsWith<IllegalArgumentException> { SchedulerConfig(maxEvidence = 0) }
    }
}
