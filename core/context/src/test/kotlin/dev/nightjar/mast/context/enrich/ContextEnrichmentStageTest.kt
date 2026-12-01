package dev.nightjar.mast.context.enrich

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextSnapshot
import dev.nightjar.mast.context.state.ContextSnapshotStore
import dev.nightjar.mast.context.state.Ev
import dev.nightjar.mast.context.state.MINUTE_NS
import dev.nightjar.mast.context.state.SECOND_NS
import dev.nightjar.mast.context.state.Stamped
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RedirectObserved
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SecurityState
import nightjar.contract.v1.Source
import org.junit.Test

class ContextEnrichmentStageTest {

    private val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
    private val stage = ContextEnrichmentStage(records)

    private fun base(atNs: Long, sim: Int) = NormalizedEvent(
        seq = atNs / SECOND_NS,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_F3,
        confidence = Confidence.CONFIDENCE_MEDIUM,
        backend = "qualcomm",
    )

    /** An identity request as the F3 mapper emits it: `protected` and `security_state` left to the context. */
    private fun identityRequest(
        atNs: Long,
        sim: Int = 0,
        type: IdentityType = IdentityType.IDENTITY_TYPE_IMSI,
        netType: NetType = NetType.NET_TYPE_LTE,
        layer: Layer = Layer.LAYER_NAS,
    ) = base(atNs, sim).copy(
        identity_requested = IdentityRequested(identity_type = type, net_type = netType, layer = layer),
    )

    private fun redirect(atNs: Long, preSecurity: Boolean = false, sim: Int = 0) = base(atNs, sim).copy(
        redirect_observed = RedirectObserved(
            source_net_type = NetType.NET_TYPE_LTE,
            target_net_type = NetType.NET_TYPE_GSM,
            kind = RedirectObserved.Kind.KIND_CONNECTION_RELEASE,
            pre_security = preSecurity,
        ),
    )

    private fun run(vararg events: NormalizedEvent): List<NormalizedEvent> = events.map { stage.process(it) }

    private fun attachToLte(t: Long, sim: Int = 0) = arrayOf(
        Ev.registration(t, RegistrationState.State.STATE_SEARCHING, sim = sim),
        Ev.registration(t + SECOND_NS, RegistrationState.State.STATE_REGISTERED_HOME, sim = sim),
    )

    private fun lteSecure(t: Long, sim: Int = 0) = arrayOf(
        Ev.authRequest(t, sim = sim),
        Ev.nasSmc(t + SECOND_NS, sim = sim),
    )

    // ----- The capture sequence: an IMSI request during attach, before the security mode command.

    @Test
    fun anImsiRequestBeforeTheSecurityModeCommandIsUnprotected() {
        val out = run(*attachToLte(0), identityRequest(2 * SECOND_NS), *lteSecure(3 * SECOND_NS))

        val identity = out[2].identity_requested!!
        assertThat(identity.protected_).isFalse()
        assertThat(identity.security_state).isEqualTo(SecurityState.SECURITY_STATE_NONE)
        assertThat(stage.filledCount).isEqualTo(1L)
    }

    @Test
    fun anIdentityRequestDuringAuthenticationIsUnprotected() {
        val out = run(*attachToLte(0), Ev.authRequest(2 * SECOND_NS), identityRequest(3 * SECOND_NS))

        assertThat(out[3].identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_AUTH_IN_PROGRESS)
        assertThat(out[3].identity_requested!!.protected_).isFalse()
    }

    @Test
    fun anIdentityRequestAfterNasSecurityIsProtected() {
        val out = run(*attachToLte(0), *lteSecure(2 * SECOND_NS), identityRequest(4 * SECOND_NS, type = IdentityType.IDENTITY_TYPE_IMEI))

        val identity = out[4].identity_requested!!
        assertThat(identity.protected_).isTrue()
        assertThat(identity.security_state).isEqualTo(SecurityState.SECURITY_STATE_NAS_SECURE)
    }

    @Test
    fun theStateIsTheOneBeforeTheEventAndTheRecordFollowsTheEvent() {
        val out = run(*attachToLte(0), identityRequest(2 * SECOND_NS))

        assertThat(out.last().identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_NONE)
        // The record keeps the time of the last event that changed it. The identity request
        // changes nothing, so the time is still the one of the registration at 1 s.
        assertThat(records.record(SimSlot(0))!!.value.lastEventNs).isEqualTo(SECOND_NS)
    }

    @Test
    fun nullIntegrityIsNotSecurity() {
        val out = run(
            *attachToLte(0),
            Ev.authRequest(2 * SECOND_NS),
            Ev.nasSmc(3 * SECOND_NS, integrity = IntegrityAlg.INTEGRITY_ALG_EIA0),
            identityRequest(4 * SECOND_NS),
        )

        assertThat(out.last().identity_requested!!.protected_).isFalse()
    }

    // ----- Unknown state: the field stays as sent, never filled as safe.

    @Test
    fun atStartTheStateIsUnknownAndNothingIsFilled() {
        val event = identityRequest(SECOND_NS)

        val out = stage.process(event)

        assertThat(out).isSameInstanceAs(event)
        assertThat(out.identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_UNSPECIFIED)
        assertThat(stage.unknownCount).isEqualTo(1L)
    }

    @Test
    fun aMonitoringGapMakesTheStateUnknownAgain() {
        val out = run(*attachToLte(0), *lteSecure(2 * SECOND_NS), Ev.gap(5 * SECOND_NS), identityRequest(6 * SECOND_NS))

        assertThat(out.last().identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_UNSPECIFIED)
        assertThat(out.last().identity_requested!!.protected_).isFalse()
    }

    @Test
    fun twoGCipheringDoesNotProtectAnLteMessage() {
        // As in the reference capture: ciphered on 2G, then the user allows LTE again and the phone
        // gets an IMSI request on LTE with no LTE security mode command in between.
        val out = run(
            Ev.netType(0, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM),
            Ev.gsmCipher(SECOND_NS, on = true),
            Ev.netType(2 * SECOND_NS, NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE),
            identityRequest(3 * SECOND_NS),
        )

        val identity = out.last().identity_requested!!
        assertThat(identity.protected_).isFalse()
        assertThat(identity.security_state).isEqualTo(SecurityState.SECURITY_STATE_UNSPECIFIED)
    }

    @Test
    fun twoGCipheringProtectsATwoGIdentityRequest() {
        val out = run(
            Ev.netType(0, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM),
            identityRequest(SECOND_NS, netType = NetType.NET_TYPE_GSM, layer = Layer.LAYER_GSM_MM),
            Ev.gsmCipher(2 * SECOND_NS, on = true),
            identityRequest(3 * SECOND_NS, netType = NetType.NET_TYPE_UNSPECIFIED, layer = Layer.LAYER_GSM_MM),
        )

        assertThat(out[1].identity_requested!!.protected_).isFalse()
        assertThat(out[1].identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_NONE)
        assertThat(out[3].identity_requested!!.protected_).isTrue()
        assertThat(out[3].identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_AS_SECURE)
    }

    @Test
    fun anLteSecurityModeCommandAfterTwoGMakesLteMessagesProtected() {
        val out = run(
            Ev.netType(0, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM),
            Ev.gsmCipher(SECOND_NS, on = true),
            Ev.netType(2 * SECOND_NS, NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE),
            Ev.nasSmc(3 * SECOND_NS),
            identityRequest(4 * SECOND_NS),
        )

        assertThat(out.last().identity_requested!!.protected_).isTrue()
    }

    @Test
    fun aStaleRestoredStateIsUnknown() = runTest {
        val saved = ContextRecord(SimSlot(0)).copy(
            securityState = Stamped(SecurityState.SECURITY_STATE_NAS_SECURE, 0L),
            lastEventNs = 0L,
        )
        val store = object : ContextSnapshotStore {
            // Saved when the state was already 15 minutes old.
            override suspend fun load(sim: SimSlot): ContextSnapshot? =
                if (sim == SimSlot(0)) ContextSnapshot.of(saved, 1_000L, 15 * MINUTE_NS) else null

            override suspend fun save(snapshot: ContextSnapshot) = Unit
        }
        // Restored 20 s after the save: the snapshot is usable, but the state is older than 10 minutes.
        records.restore(store, nowWallMs = 21_000L, nowElapsedNs = 20 * MINUTE_NS)
        assertThat(records.record(SimSlot(0))!!.value.securityState!!.stale).isTrue()

        val out = stage.process(identityRequest(20 * MINUTE_NS + SECOND_NS))

        assertThat(out.identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_UNSPECIFIED)
    }

    @Test
    fun aSecureStateWithoutAKnownFamilyIsUnknown() = runTest {
        // A fresh restored secure state: the stage did not see the command that reached it.
        val saved = ContextRecord(SimSlot(0)).copy(
            securityState = Stamped(SecurityState.SECURITY_STATE_NAS_SECURE, 0L),
            lastEventNs = 0L,
        )
        val store = object : ContextSnapshotStore {
            override suspend fun load(sim: SimSlot): ContextSnapshot? =
                if (sim == SimSlot(0)) ContextSnapshot.of(saved, 1_000L, 0L) else null

            override suspend fun save(snapshot: ContextSnapshot) = Unit
        }
        records.restore(store, nowWallMs = 2_000L, nowElapsedNs = SECOND_NS)

        val out = stage.process(identityRequest(2 * SECOND_NS))

        assertThat(out.identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_UNSPECIFIED)
        assertThat(out.identity_requested!!.protected_).isFalse()
    }

    // ----- Fields the producer set are never changed.

    @Test
    fun aProducerSetSecurityStateIsKept() {
        val event = identityRequest(3 * SECOND_NS).let {
            it.copy(identity_requested = it.identity_requested!!.copy(security_state = SecurityState.SECURITY_STATE_NONE))
        }
        run(*attachToLte(0), *lteSecure(SECOND_NS))

        assertThat(stage.process(event)).isSameInstanceAs(event)
    }

    // ----- Rejects.

    @Test
    fun aRejectBeforeSecurityIsUnprotected() {
        val out = run(*attachToLte(0), Ev.reject(2 * SECOND_NS, RejectReceived.Protection.PROTECTION_UNSPECIFIED))

        assertThat(out.last().reject_received!!.protection).isEqualTo(RejectReceived.Protection.PROTECTION_UNPROTECTED)
        assertThat(records.record(SimSlot(0))!!.value.lastReject!!.protection)
            .isEqualTo(dev.nightjar.mast.context.state.RejectProtection.UNPROTECTED)
    }

    @Test
    fun aRejectInASecureContextStaysUnknown() {
        val reject = Ev.reject(4 * SECOND_NS, RejectReceived.Protection.PROTECTION_UNSPECIFIED)
        run(*attachToLte(0), *lteSecure(2 * SECOND_NS))

        val out = stage.process(reject)

        assertThat(out.reject_received!!.protection).isEqualTo(RejectReceived.Protection.PROTECTION_UNSPECIFIED)
        assertThat(out.reject_received!!.protected_).isFalse()
    }

    @Test
    fun aRejectWithKnownProtectionIsKept() {
        run(*attachToLte(0))
        val reject = Ev.reject(2 * SECOND_NS, RejectReceived.Protection.PROTECTION_PROTECTED, legacy = true)

        assertThat(stage.process(reject)).isSameInstanceAs(reject)
    }

    // ----- Redirects.

    @Test
    fun aReleaseBeforeAccessStratumSecurityIsPreSecurity() {
        val beforeNas = run(*attachToLte(0), redirect(2 * SECOND_NS)).last()
        assertThat(beforeNas.redirect_observed!!.pre_security).isTrue()

        val afterNasOnly = run(*lteSecure(3 * SECOND_NS), redirect(5 * SECOND_NS)).last()
        assertThat(afterNasOnly.redirect_observed!!.pre_security).isTrue()
    }

    @Test
    fun aReleaseAfterAccessStratumSecurityIsNotPreSecurity() {
        val out = run(*attachToLte(0), *lteSecure(2 * SECOND_NS), Ev.asSmc(4 * SECOND_NS), redirect(5 * SECOND_NS))

        assertThat(out.last().redirect_observed!!.pre_security).isFalse()
        assertThat(stage.filledCount).isEqualTo(0L)
    }

    @Test
    fun aRedirectThatIsAlreadyPreSecurityIsKept() {
        run(*attachToLte(0), *lteSecure(2 * SECOND_NS), Ev.asSmc(4 * SECOND_NS))
        val event = redirect(5 * SECOND_NS, preSecurity = true)

        assertThat(stage.process(event)).isSameInstanceAs(event)
    }

    // ----- SIMs.

    @Test
    fun eachSimUsesItsOwnState() {
        run(*attachToLte(0, sim = 0), *lteSecure(2 * SECOND_NS, sim = 0), *attachToLte(0, sim = 1))

        val sim0 = stage.process(identityRequest(5 * SECOND_NS, sim = 0)).identity_requested!!
        val sim1 = stage.process(identityRequest(5 * SECOND_NS, sim = 1)).identity_requested!!

        assertThat(sim0.protected_).isTrue()
        assertThat(sim1.protected_).isFalse()
    }

    @Test
    fun aMessageWithoutASimIsFilledOnlyOnAOneSimPhone() {
        run(*attachToLte(0))
        val noSim = identityRequest(2 * SECOND_NS, sim = -1)
        assertThat(stage.process(noSim)).isSameInstanceAs(noSim)

        val single = ContextRecords(listOf(SimSlot(0)))
        val oneSim = ContextEnrichmentStage(single)
        attachToLte(0).forEach { oneSim.process(it) }
        assertThat(oneSim.process(noSim).identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_NONE)
    }

    @Test
    fun aMessageForAnUnknownSlotIsLeftAsSent() {
        val event = identityRequest(SECOND_NS, sim = 3)

        assertThat(stage.process(event)).isSameInstanceAs(event)
    }

    @Test
    fun aRadioReleaseKeepsTheNasContextAndTheAccessStratumCommandProtectsTheNewConnection() {
        val markedProtected = identityRequest(11 * SECOND_NS, type = IdentityType.IDENTITY_TYPE_IMEI).let {
            it.copy(identity_requested = it.identity_requested!!.copy(protected_ = true))
        }
        val out = run(
            *attachToLte(0),
            *lteSecure(2 * SECOND_NS),
            Ev.asSmc(4 * SECOND_NS),
            Ev.rrc(5 * SECOND_NS, RrcEventObserved.Kind.KIND_CONNECTION_RELEASE),
            Ev.asSmc(6 * SECOND_NS),
            identityRequest(7 * SECOND_NS, type = IdentityType.IDENTITY_TYPE_IMEI),
            Ev.rrc(8 * SECOND_NS, RrcEventObserved.Kind.KIND_CONNECTION_RELEASE),
            identityRequest(9 * SECOND_NS, type = IdentityType.IDENTITY_TYPE_IMEI),
            Ev.reject(10 * SECOND_NS, RejectReceived.Protection.PROTECTION_UNSPECIFIED),
            markedProtected,
        )

        // After idle, the access-stratum command of the new connection: protected.
        val afterReconnect = out[out.size - 5].identity_requested!!
        assertThat(afterReconnect.security_state).isEqualTo(SecurityState.SECURITY_STATE_AS_SECURE)
        assertThat(afterReconnect.protected_).isTrue()
        // After idle, before any security mode command of the new connection, with no protection
        // from the message header: a plain message.
        val beforeCommand = out[out.size - 3].identity_requested!!
        assertThat(beforeCommand.security_state).isEqualTo(SecurityState.SECURITY_STATE_NONE)
        assertThat(beforeCommand.protected_).isFalse()
        // The NAS context itself survives: a reject stays unknown, not unprotected.
        assertThat(out[out.size - 2].reject_received!!.protection).isEqualTo(RejectReceived.Protection.PROTECTION_UNSPECIFIED)
        // A request that the producer marked protected from its header stays as sent.
        assertThat(out.last().identity_requested!!.protected_).isTrue()
        assertThat(out.last().identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_UNSPECIFIED)
    }

    @Test
    fun aNewAttachAfterIdleNeedsNewSecurity() {
        val attach = Ev.authRequest(6 * SECOND_NS).copy(
            nas_procedure_observed = NasProcedureObserved(procedure = NasProcedureObserved.Procedure.PROCEDURE_ATTACH_REQUEST),
        )
        val out = run(
            *attachToLte(0),
            *lteSecure(2 * SECOND_NS),
            Ev.rrc(5 * SECOND_NS, RrcEventObserved.Kind.KIND_CONNECTION_RELEASE),
            attach,
            identityRequest(7 * SECOND_NS, type = IdentityType.IDENTITY_TYPE_IMEI),
        )

        assertThat(out.last().identity_requested!!.security_state).isEqualTo(SecurityState.SECURITY_STATE_NONE)
        assertThat(out.last().identity_requested!!.protected_).isFalse()
    }
}
