package dev.nightjar.mast.detection.dsl

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.analyzer.descriptor.EmitSeverity
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.detection.dsl.GuardFixtures.FROZEN_CLOCK
import dev.nightjar.mast.detection.dsl.GuardFixtures.SCHEMA
import org.junit.Test

/**
 * Descriptors whose expressions try to exhaust the runtime. The schema reader in `:core:api`
 * rejects them when it reads YAML, but the runtime must not depend on that: a descriptor object
 * can also come from code or from a newer reader. The compiler rejects every one of them before
 * any evaluation.
 */
class HostileDescriptorTest {

    private val sample: AnalyzerDescriptor = AnalyzerDescriptorYaml.decode(IDENTITY_REQUEST_YAML)

    private fun withGuard(index: Int, guard: String): AnalyzerDescriptor =
        sample.copy(
            transitions = sample.transitions.mapIndexed { i, t -> if (i == index) t.copy(guard = guard) else t },
        )

    private fun problemsOf(descriptor: AnalyzerDescriptor): List<DescriptorGuards.Problem> {
        val result = DescriptorGuards.compile(descriptor, SCHEMA)
        assertThat(result).isInstanceOf(DescriptorGuards.Result.Failed::class.java)
        return (result as DescriptorGuards.Result.Failed).problems
    }

    @Test
    fun `the sample descriptor compiles every guard and severity`() {
        val result = DescriptorGuards.compile(sample, SCHEMA)
        val guards = (result as DescriptorGuards.Result.Ok).guards
        assertThat(guards.transitionGuards).hasSize(sample.transitions.size)
        assertThat(guards.transitionGuards.count { it != null }).isEqualTo(3)
        assertThat(guards.transitionSeverities.filterNotNull().flatMap { it.leaves })
            .containsExactly(RawSeverity.HIGH, RawSeverity.LOW, RawSeverity.INFO)
        assertThat(guards.predicate).isNull()
        assertThat(guards.emitSeverity).isNull()
    }

    @Test
    fun `the compiled sample guard gives the documented result`() {
        val guards = (DescriptorGuards.compile(sample, SCHEMA) as DescriptorGuards.Result.Ok).guards
        val imsiBeforeSecurity = checkNotNull(guards.transitionGuards[1])
        val context = FakeGuardContext(
            event = mapOf(
                listOf("identity_type") to GuardValue.Constant("IMSI"),
                listOf("security_state") to GuardValue.ofProtoEnum("SECURITY_STATE_NONE", "SECURITY_STATE_"),
            ),
            attachWindow = false,
        )
        assertThat(GuardEvaluator(nanoTime = FROZEN_CLOCK).evaluate(imsiBeforeSecurity, context).passed).isTrue()
    }

    @Test
    fun `deep parenthesis nesting is rejected at compile time`() {
        val problems = problemsOf(withGuard(1, "(".repeat(70) + "true" + ")".repeat(70)))
        assertThat(problems.single().path).isEqualTo("transitions[1].if")
        assertThat(problems.single().error.detail).contains("nested too deeply")
    }

    @Test
    fun `a long chain of negations is rejected at compile time`() {
        val nesting = problemsOf(withGuard(1, "!".repeat(100) + "roaming()"))
        assertThat(nesting.single().error.detail).contains("nested too deeply")
        val depth = problemsOf(withGuard(1, "!".repeat(17) + "roaming()"))
        assertThat(depth.single().error.detail).contains("deeper than 16 levels")
    }

    @Test
    fun `a huge text literal is rejected at compile time`() {
        val problems = problemsOf(withGuard(1, "ctx.cell.plmn == '" + "a".repeat(5_000) + "'"))
        assertThat(problems.single().error.detail).contains("longer than 1024 characters")
    }

    @Test
    fun `a huge number literal is rejected at compile time`() {
        val problems = problemsOf(withGuard(1, "ctx.cell.pci > 1" + "0".repeat(400)))
        assertThat(problems.single().error.detail).contains("too large")
    }

    @Test
    fun `an expression with more than 64 nodes is rejected at compile time`() {
        val problems = problemsOf(withGuard(1, (1..33).joinToString(" || ") { "roaming()" }))
        assertThat(problems.single().error.detail).contains("more than 64 nodes")
    }

    @Test
    fun `a hostile severity expression is rejected at compile time`() {
        val hostile = sample.copy(
            transitions = sample.transitions.mapIndexed { i, t ->
                if (i == 2) {
                    val deep = EmitSeverity.Conditional("(".repeat(70) + "HIGH" + ")".repeat(70))
                    t.copy(emit = t.emit?.copy(severity = deep))
                } else {
                    t
                }
            },
        )
        val problems = problemsOf(hostile)
        assertThat(problems.single().path).isEqualTo("transitions[2].emit.severity")
        assertThat(problems.single().error.detail).contains("nested too deeply")
    }

    @Test
    fun `every bad expression is reported with its path, in descriptor order`() {
        val hostile = sample.copy(
            transitions = sample.transitions.mapIndexed { i, t ->
                when (i) {
                    1 -> t.copy(guard = "(".repeat(70) + "true" + ")".repeat(70))
                    4 -> t.copy(guard = "event.no_such_field == 1")
                    5 -> t.copy(guard = "event.identity_type == IMSI")
                    else -> t
                }
            },
            predicate = "ctx.cell.pci",
            emit = sample.transitions[1].emit?.copy(severity = EmitSeverity.Conditional("roaming() ? HIGH : MEDIUM")),
        )
        val problems = problemsOf(hostile)
        assertThat(problems.map { it.path }).containsExactly(
            "transitions[1].if",
            "transitions[4].if",
            "transitions[5].if",
            "predicate",
            "emit.severity",
        ).inOrder()
        // Transition 5 has "after" only, so it has no event.
        assertThat(problems[2].error.detail).contains("has no event")
    }

    private companion object {
        // The identity request sample of the descriptor schema, with synthetic values only.
        val IDENTITY_REQUEST_YAML = """
            id: identity_request
            version: 5
            feature_id: identity_request
            kind: sequence
            requires:
              all: [obs.nas.identity_request, obs.nas.identity_type]
            optional: [obs.nas.security_mode, obs.cell.serving]
            unavailable:
              - state: needs_install
                reason: "@string/identity_request_needs_install"
              - state: needs_permission
                reason: "@string/identity_request_needs_permission"
            min_install_level: L1
            consumes: [IdentityRequested, SecurityModeObserved, RegistrationState]
            min_confidence: MEDIUM
            default_enabled: true
            severity_out: [HIGH, LOW, INFO]
            states: [idle, attaching, secured]
            transitions:
              - from: idle
                on: RegistrationState
                to: attaching
              - from: attaching
                on: IdentityRequested
                if: "event.identity_type == IMSI && event.security_state == NONE && !attachWindow()"
                emit: { reason: imsi_before_security, severity: HIGH }
                to: attaching
              - from: attaching
                on: IdentityRequested
                if: "event.identity_type == IMSI && attachWindow() && !homeNetwork()"
                emit: { reason: imsi_in_attach_window_abroad, severity: LOW }
                to: attaching
              - from: attaching
                on: SecurityModeObserved
                to: secured
              - from: secured
                on: IdentityRequested
                if: "event.identity_type == IMEI"
                emit: { reason: imei_after_security, severity: INFO }
                to: secured
              - from: secured
                after: 30m
                to: idle
            signals:
              - { key: imsi_before_security, raw: HIGH, class: STRONG, incident_type: SIM_ID_REQUESTED }
              - { key: imsi_in_attach_window_abroad, raw: LOW, incident_type: SIM_ID_REQUESTED }
              - { key: imei_after_security, raw: INFO, incident_type: SIM_ID_REQUESTED }
            gates: [attach_window, roaming_foreign_plmn]
            fp_note: "@string/identity_request_fp_note"
            strings:
              title: "@string/identity_request_title"
              summary: "@string/identity_request_summary"
              innocentCauses: ["@string/identity_request_cause_first_attach"]
              whatToDo: ["@string/identity_request_do_block_2g"]
              learnMore: "@string/identity_request_learn_more"
            sources:
              - ref: "3GPP TS 24.301, identification procedure"
                url: "https://www.3gpp.org/ftp/Specs/archive/24_series/24.301/"
            changelog:
              - { version: 5, date: "2026-11-01", change: "Add the security-state guard." }
              - { version: 4, date: "2026-10-01", change: "Add the attach-window gate." }
            budget_ms: 2
        """.trimIndent()
    }
}
