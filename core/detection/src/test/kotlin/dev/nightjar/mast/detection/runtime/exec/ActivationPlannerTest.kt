package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.detection.runtime.compile.CompileFixtures
import nightjar.contract.v1.Confidence
import org.junit.Test

class ActivationPlannerTest {

    private val identity = Analyzers.identity
    private val nullCipher = Analyzers.nullCipher

    @Test
    fun `with every capability and source an analyzer runs`() {
        val report = ActivationPlanner.evaluate(listOf(nullCipher, identity), everythingAvailable())
        assertThat(report.activeIds).containsExactly("identity_request_sequence", "null_cipher").inOrder()
        assertThat(report.analyzers.map { it.id }).containsExactly("identity_request_sequence", "null_cipher").inOrder()
    }

    @Test
    fun `nothing known activates nothing`() {
        val report = ActivationPlanner.evaluate(listOf(identity, nullCipher), ActivationInputs.NOTHING_KNOWN)
        assertThat(report.activeIds).isEmpty()
        assertThat(report.of("null_cipher")?.blockers)
            .contains(Blocker(BlockReason.CAPABILITY_UNKNOWN, "obs.nas.security_mode"))
    }

    @Test
    fun `an unknown capability blocks the analyzer and is reported, not silent`() {
        val inputs = everythingAvailable().let {
            it.copy(capabilities = it.capabilities - cap("obs.nas.identity_type"))
        }
        val activation = ActivationPlanner.evaluate(listOf(identity), inputs).of("identity_request_sequence")
        assertThat(activation?.active).isFalse()
        assertThat(activation?.blockers)
            .containsExactly(Blocker(BlockReason.CAPABILITY_UNKNOWN, "obs.nas.identity_type"))
    }

    @Test
    fun `an unavailable, missing-install, missing-permission or unverified capability blocks the analyzer`() {
        for (status in listOf(
            AvailabilityStatus.UNAVAILABLE,
            AvailabilityStatus.NEEDS_INSTALL,
            AvailabilityStatus.NEEDS_PERMISSION,
            AvailabilityStatus.UNVERIFIED,
        )) {
            val inputs = everythingAvailable().let {
                it.copy(capabilities = it.capabilities + (cap("obs.nas.security_mode") to withStatus(status)))
            }
            val blockers = ActivationPlanner.blockersOf(nullCipher.descriptor, inputs)
            assertThat(blockers).containsExactly(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, "obs.nas.security_mode"))
        }
    }

    @Test
    fun `a degraded capability still lets the analyzer run`() {
        val inputs = everythingAvailable().let {
            val degraded = withStatus(AvailabilityStatus.DEGRADED)
            it.copy(capabilities = it.capabilities + (cap("obs.nas.security_mode") to degraded))
        }
        assertThat(ActivationPlanner.blockersOf(nullCipher.descriptor, inputs)).isEmpty()
    }

    @Test
    fun `an unknown source or an unknown confidence of a required type blocks the analyzer`() {
        val missing = everythingAvailable().let {
            it.copy(reachableConfidence = it.reachableConfidence - "IdentityRequested")
        }
        assertThat(ActivationPlanner.blockersOf(identity.descriptor, missing))
            .containsExactly(Blocker(BlockReason.SOURCE_UNKNOWN, "IdentityRequested"))
        val unspecified = everythingAvailable().let {
            val unknown = Confidence.CONFIDENCE_UNSPECIFIED
            it.copy(reachableConfidence = it.reachableConfidence + ("IdentityRequested" to unknown))
        }
        assertThat(ActivationPlanner.blockersOf(identity.descriptor, unspecified))
            .containsExactly(Blocker(BlockReason.SOURCE_UNKNOWN, "IdentityRequested"))
    }

    @Test
    fun `an optional input without a source never blocks the analyzer`() {
        // No required capability provides RegistrationState or SecurityModeObserved for the
        // identity fixture, so both are optional inputs.
        val missing = everythingAvailable().let {
            it.copy(reachableConfidence = it.reachableConfidence - "RegistrationState" - "SecurityModeObserved")
        }
        assertThat(ActivationPlanner.blockersOf(identity.descriptor, missing)).isEmpty()
    }

    @Test
    fun `an optional input below the minimum confidence never blocks the analyzer`() {
        val low = everythingAvailable().let {
            it.copy(reachableConfidence = it.reachableConfidence + ("RegistrationState" to Confidence.CONFIDENCE_LOW))
        }
        assertThat(ActivationPlanner.blockersOf(identity.descriptor, low)).isEmpty()
    }

    @Test
    fun `a usable required capability whose provided events are not known blocks the analyzer and is reported`() {
        val inputs = everythingAvailable().let {
            it.copy(providedEventTypes = it.providedEventTypes - cap("obs.nas.security_mode"))
        }
        assertThat(ActivationPlanner.blockersOf(nullCipher.descriptor, inputs))
            .containsExactly(Blocker(BlockReason.PROVIDED_EVENTS_UNKNOWN, "obs.nas.security_mode"))
    }

    @Test
    fun `an unknown capability is reported once, not also for its provided events`() {
        val inputs = everythingAvailable().let {
            it.copy(
                capabilities = it.capabilities - cap("obs.nas.security_mode"),
                providedEventTypes = it.providedEventTypes - cap("obs.nas.security_mode"),
            )
        }
        assertThat(ActivationPlanner.blockersOf(nullCipher.descriptor, inputs))
            .containsExactly(Blocker(BlockReason.CAPABILITY_UNKNOWN, "obs.nas.security_mode"))
    }

    @Test
    fun `event types that a required capability provides but the analyzer does not consume are ignored`() {
        val provided = setOf("SecurityModeObserved", "RejectReceived")
        val inputs = everythingAvailable().let {
            it.copy(providedEventTypes = it.providedEventTypes + (cap("obs.nas.security_mode") to provided))
        }
        assertThat(ActivationPlanner.blockersOf(nullCipher.descriptor, inputs)).isEmpty()
    }

    @Test
    fun `a source below the minimum confidence blocks the analyzer`() {
        // The null cipher analyzer needs high confidence.
        val medium = everythingAvailable().let {
            val medium = Confidence.CONFIDENCE_MEDIUM
            it.copy(reachableConfidence = it.reachableConfidence + ("SecurityModeObserved" to medium))
        }
        assertThat(ActivationPlanner.blockersOf(nullCipher.descriptor, medium))
            .containsExactly(Blocker(BlockReason.CONFIDENCE_TOO_LOW, "SecurityModeObserved"))
    }

    @Test
    fun `required context event types never need the minimum confidence`() {
        // The descriptor needs high confidence, and its capability provides both context types.
        val context = listOf("NetTypeChanged", "EnforcementEvent")
        val descriptor = nullCipher.descriptor.copy(consumes = listOf("SecurityModeObserved") + context)
        val base = everythingAvailable()
        val provided = setOf("SecurityModeObserved") + context
        val inputs = base.copy(
            providedEventTypes = base.providedEventTypes + (cap("obs.nas.security_mode") to provided),
            reachableConfidence = base.reachableConfidence + mapOf(
                "NetTypeChanged" to Confidence.CONFIDENCE_LOW,
                "EnforcementEvent" to Confidence.CONFIDENCE_UNSPECIFIED,
            ),
        )
        assertThat(ActivationPlanner.blockersOf(descriptor, inputs)).isEmpty()
        // The other required type still needs the minimum.
        val low = inputs.copy(
            reachableConfidence = inputs.reachableConfidence + ("SecurityModeObserved" to Confidence.CONFIDENCE_LOW),
        )
        assertThat(ActivationPlanner.blockersOf(descriptor, low))
            .containsExactly(Blocker(BlockReason.CONFIDENCE_TOO_LOW, "SecurityModeObserved"))
    }

    @Test
    fun `the context event types are the phone, NightJar and monitoring state types`() {
        assertThat(CONTEXT_EVENT_TYPES).containsExactly(
            "EnforcementEvent",
            "NetTypeChanged",
            "SimChanged",
            "RadioPowerChanged",
            "RegistrationState",
            "MonitoringGap",
        )
    }

    @Test
    fun `the same descriptor activates on the modem log, over-the-air and radio HAL tiers without code change`() {
        val tiers = mapOf(
            "modem log, medium" to Confidence.CONFIDENCE_MEDIUM,
            "over the air, high" to Confidence.CONFIDENCE_HIGH,
            "radio HAL, medium" to Confidence.CONFIDENCE_MEDIUM,
        )
        for ((tier, confidence) in tiers) {
            val inputs = everythingAvailable().let { base ->
                base.copy(reachableConfidence = base.reachableConfidence.mapValues { confidence })
            }
            assertWithMessage(tier)
                .that(ActivationPlanner.evaluate(listOf(identity), inputs).activeIds)
                .containsExactly("identity_request_sequence")
        }
    }

    @Test
    fun `an override turns an analyzer off and the descriptor default stays otherwise`() {
        val off = everythingAvailable().copy(enabledOverrides = mapOf("identity_request_sequence" to false))
        val report = ActivationPlanner.evaluate(listOf(identity, nullCipher), off)
        assertThat(report.of("identity_request_sequence")?.blockers)
            .containsExactly(Blocker(BlockReason.DISABLED, "identity_request_sequence"))
        assertThat(report.activeIds).containsExactly("null_cipher")
    }

    @Test
    fun `an override turns on an analyzer that is off by default`() {
        val rate = CompileFixtures.compiled(CompileFixtures.RATE)
        val base = ActivationInputs(
            capabilities = mapOf(cap("obs.nas.identity_request") to available()),
            reachableConfidence = mapOf("IdentityRequested" to Confidence.CONFIDENCE_LOW),
            providedEventTypes = mapOf(cap("obs.nas.identity_request") to setOf("IdentityRequested")),
        )
        assertThat(ActivationPlanner.blockersOf(rate.descriptor, base))
            .containsExactly(Blocker(BlockReason.DISABLED, "identity_exposure_rate"))
        val on = base.copy(enabledOverrides = mapOf("identity_exposure_rate" to true))
        assertThat(ActivationPlanner.blockersOf(rate.descriptor, on)).isEmpty()
    }

    @Test
    fun `one usable capability of the any set is enough, none reports each one`() {
        val yaml = CompileFixtures.replaceLine(
            CompileFixtures.SIGNATURE,
            "requires:",
            "requires: { any: [obs.nas.security_mode, obs.cell.serving] }",
        )
        val descriptor = CompileFixtures.decode(yaml)
        val one = everythingAvailable().let { it.copy(capabilities = it.capabilities - cap("obs.cell.serving")) }
        assertThat(ActivationPlanner.blockersOf(descriptor, one)).isEmpty()
        val none = everythingAvailable().let {
            it.copy(
                capabilities = it.capabilities - cap("obs.cell.serving") +
                    (cap("obs.nas.security_mode") to withStatus(AvailabilityStatus.UNAVAILABLE)),
            )
        }
        assertThat(ActivationPlanner.blockersOf(descriptor, none)).containsExactly(
            Blocker(BlockReason.CAPABILITY_UNKNOWN, "obs.cell.serving"),
            Blocker(BlockReason.CAPABILITY_UNAVAILABLE, "obs.nas.security_mode"),
        ).inOrder()
    }

    @Test
    fun `an event type name that this app does not know blocks the analyzer`() {
        val descriptor = nullCipher.descriptor.copy(consumes = listOf("NoSuchEvent"))
        assertThat(ActivationPlanner.blockersOf(descriptor, everythingAvailable()))
            .containsExactly(Blocker(BlockReason.EVENT_TYPE_UNKNOWN, "NoSuchEvent"))
    }

    @Test
    fun `every reason is listed, in check order`() {
        val descriptor = nullCipher.descriptor.copy(
            requires = nullCipher.descriptor.requires.copy(
                all = setOf(cap("obs.nas.security_mode"), cap("obs.cell.serving")),
            ),
        )
        val inputs = ActivationInputs(
            capabilities = mapOf(cap("obs.nas.security_mode") to available()),
            reachableConfidence = mapOf("SecurityModeObserved" to Confidence.CONFIDENCE_LOW),
            providedEventTypes = mapOf(cap("obs.nas.security_mode") to setOf("SecurityModeObserved")),
            enabledOverrides = mapOf("null_cipher" to false),
        )
        assertThat(ActivationPlanner.blockersOf(descriptor, inputs)).containsExactly(
            Blocker(BlockReason.DISABLED, "null_cipher"),
            Blocker(BlockReason.CAPABILITY_UNKNOWN, "obs.cell.serving"),
            Blocker(BlockReason.CONFIDENCE_TOO_LOW, "SecurityModeObserved"),
        ).inOrder()
    }

    @Test
    fun `a duplicated analyzer ID is reported and the first one counts`() {
        val report = ActivationPlanner.evaluate(listOf(nullCipher, nullCipher, identity), everythingAvailable())
        assertThat(report.duplicateIds).containsExactly("null_cipher")
        assertThat(report.analyzers.map { it.id }).containsExactly("identity_request_sequence", "null_cipher").inOrder()
    }
}
