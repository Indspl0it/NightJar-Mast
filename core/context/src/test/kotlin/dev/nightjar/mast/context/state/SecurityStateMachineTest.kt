package dev.nightjar.mast.context.state

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SecurityState
import nightjar.contract.v1.SecurityState.SECURITY_STATE_AS_SECURE
import nightjar.contract.v1.SecurityState.SECURITY_STATE_AUTH_IN_PROGRESS
import nightjar.contract.v1.SecurityState.SECURITY_STATE_NAS_SECURE
import nightjar.contract.v1.SecurityState.SECURITY_STATE_NONE
import org.junit.Test

class SecurityStateMachineTest {

    /** Runs [events] from [start] and returns the state after each one. */
    private fun run(start: SecurityState?, vararg events: NormalizedEvent): List<SecurityState?> {
        var state = start
        return events.map { event ->
            state = SecurityStateMachine.next(state, event)
            state
        }
    }

    @Test
    fun fullAttachReachesAccessStratumSecurity() {
        val states = run(SECURITY_STATE_NONE, Ev.authRequest(1), Ev.nasSmc(2), Ev.asSmc(3))

        assertThat(states).containsExactly(
            SECURITY_STATE_AUTH_IN_PROGRESS,
            SECURITY_STATE_NAS_SECURE,
            SECURITY_STATE_AS_SECURE,
        ).inOrder()
    }

    @Test
    fun anAuthenticationRequestFromUnknownStartsAuthentication() {
        assertThat(run(null, Ev.authRequest(1))).containsExactly(SECURITY_STATE_AUTH_IN_PROGRESS)
    }

    @Test
    fun aNewAuthenticationInASecureConnectionKeepsTheState() {
        assertThat(run(SECURITY_STATE_AS_SECURE, Ev.authRequest(1))).containsExactly(SECURITY_STATE_AS_SECURE)
    }

    @Test
    fun nullIntegrityIsNotNasSecurity() {
        val states = run(
            SECURITY_STATE_AUTH_IN_PROGRESS,
            Ev.nasSmc(1, integrity = IntegrityAlg.INTEGRITY_ALG_EIA0),
            Ev.nasSmc(2, integrity = IntegrityAlg.INTEGRITY_ALG_NOT_SIGNALLED),
            Ev.nasSmc(3, integrity = IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED),
        )

        assertThat(states).containsExactly(
            SECURITY_STATE_AUTH_IN_PROGRESS,
            SECURITY_STATE_AUTH_IN_PROGRESS,
            SECURITY_STATE_AUTH_IN_PROGRESS,
        ).inOrder()
    }

    @Test
    fun aRejectedSecurityModeCommandChangesNothing() {
        assertThat(run(SECURITY_STATE_AUTH_IN_PROGRESS, Ev.nasSmc(1, accepted = false)))
            .containsExactly(SECURITY_STATE_AUTH_IN_PROGRESS)
    }

    @Test
    fun accessStratumSecurityNeedsNasSecurityFirst() {
        assertThat(run(SECURITY_STATE_AUTH_IN_PROGRESS, Ev.asSmc(1))).containsExactly(SECURITY_STATE_AUTH_IN_PROGRESS)
        assertThat(run(SECURITY_STATE_NONE, Ev.asSmc(1))).containsExactly(SECURITY_STATE_NONE)
        assertThat(run(null, Ev.asSmc(1))).containsExactly(null)
    }

    @Test
    fun connectionReleaseKeepsTheNasContextAndSuspendKeepsAll() {
        val release = RrcEventObserved.Kind.KIND_CONNECTION_RELEASE
        assertThat(run(SECURITY_STATE_AS_SECURE, Ev.rrc(1, release))).containsExactly(SECURITY_STATE_NAS_SECURE)
        assertThat(run(SECURITY_STATE_NAS_SECURE, Ev.rrc(1, release))).containsExactly(SECURITY_STATE_NAS_SECURE)
        assertThat(run(SECURITY_STATE_NONE, Ev.rrc(1, release))).containsExactly(SECURITY_STATE_NONE)
        assertThat(run(null, Ev.rrc(1, release))).containsExactly(null)
        assertThat(run(SECURITY_STATE_AS_SECURE, Ev.rrc(1, RrcEventObserved.Kind.KIND_SUSPEND_TO_INACTIVE)))
            .containsExactly(SECURITY_STATE_AS_SECURE)
    }

    @Test
    fun aReleaseDuringAuthenticationEstablishedNothing() {
        assertThat(run(SECURITY_STATE_AUTH_IN_PROGRESS, Ev.rrc(1, RrcEventObserved.Kind.KIND_CONNECTION_RELEASE)))
            .containsExactly(SECURITY_STATE_NONE)
    }

    @Test
    fun idleThenAnAccessStratumCommandOnlyRestoresAccessStratumSecurity() {
        val states = run(
            SECURITY_STATE_NONE,
            Ev.authRequest(1),
            Ev.nasSmc(2),
            Ev.asSmc(3),
            Ev.rrc(4, RrcEventObserved.Kind.KIND_CONNECTION_RELEASE),
            Ev.asSmc(5),
        )

        assertThat(states).containsExactly(
            SECURITY_STATE_AUTH_IN_PROGRESS,
            SECURITY_STATE_NAS_SECURE,
            SECURITY_STATE_AS_SECURE,
            SECURITY_STATE_NAS_SECURE,
            SECURITY_STATE_AS_SECURE,
        ).inOrder()
    }

    @Test
    fun aTwoGReleaseResetsBecauseTwoGHasNoNasContext() {
        val named = Ev.rrc(1, RrcEventObserved.Kind.KIND_CONNECTION_RELEASE).let {
            it.copy(rrc_event_observed = it.rrc_event_observed!!.copy(net_type = NetType.NET_TYPE_GSM))
        }
        assertThat(SecurityStateMachine.next(SECURITY_STATE_AS_SECURE, named)).isEqualTo(SECURITY_STATE_NONE)

        val unnamed = Ev.rrc(1, RrcEventObserved.Kind.KIND_CONNECTION_RELEASE).let {
            it.copy(rrc_event_observed = it.rrc_event_observed!!.copy(net_type = NetType.NET_TYPE_UNSPECIFIED))
        }
        assertThat(SecurityStateMachine.next(SECURITY_STATE_AS_SECURE, unnamed, NetType.NET_TYPE_GSM))
            .isEqualTo(SECURITY_STATE_NONE)
        assertThat(SecurityStateMachine.next(SECURITY_STATE_AS_SECURE, unnamed, NetType.NET_TYPE_LTE))
            .isEqualTo(SECURITY_STATE_NAS_SECURE)
        assertThat(SecurityStateMachine.next(SECURITY_STATE_AS_SECURE, unnamed, null))
            .isEqualTo(SECURITY_STATE_NAS_SECURE)
    }

    @Test
    fun detachAuthRejectAndANewAttachReset() {
        for (procedure in listOf(
            NasProcedureObserved.Procedure.PROCEDURE_DETACH_UE,
            NasProcedureObserved.Procedure.PROCEDURE_DETACH_NW,
            NasProcedureObserved.Procedure.PROCEDURE_AUTH_REJECT,
            NasProcedureObserved.Procedure.PROCEDURE_ATTACH_REQUEST,
        )) {
            val event = Ev.authRequest(1).copy(nas_procedure_observed = NasProcedureObserved(procedure = procedure))
            assertThat(run(SECURITY_STATE_NAS_SECURE, event)).containsExactly(SECURITY_STATE_NONE)
        }
        val tau = Ev.authRequest(1).copy(
            nas_procedure_observed = NasProcedureObserved(procedure = NasProcedureObserved.Procedure.PROCEDURE_TAU_REQUEST),
        )
        assertThat(run(SECURITY_STATE_NAS_SECURE, tau)).containsExactly(SECURITY_STATE_NAS_SECURE)
    }

    @Test
    fun aChangeTo2gResetsUntilTheCipheringIndication() {
        val states = run(
            SECURITY_STATE_AS_SECURE,
            Ev.netType(1, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM),
            Ev.gsmCipher(2, on = true),
        )

        assertThat(states).containsExactly(SECURITY_STATE_NONE, SECURITY_STATE_AS_SECURE).inOrder()
    }

    @Test
    fun cipheringOffOn2gIsNoSecurity() {
        assertThat(run(SECURITY_STATE_AS_SECURE, Ev.gsmCipher(1, on = false))).containsExactly(SECURITY_STATE_NONE)
    }

    @Test
    fun aChangeBetweenNewerTypesKeepsTheState() {
        assertThat(run(SECURITY_STATE_AS_SECURE, Ev.netType(1, NetType.NET_TYPE_LTE, NetType.NET_TYPE_NR_NSA)))
            .containsExactly(SECURITY_STATE_AS_SECURE)
    }

    @Test
    fun registrationLossResets() {
        for (state in SecurityStateMachine.REGISTRATION_LOSS) {
            assertThat(run(SECURITY_STATE_AS_SECURE, Ev.registration(1, state))).containsExactly(SECURITY_STATE_NONE)
        }
        assertThat(run(SECURITY_STATE_AS_SECURE, Ev.registration(1, RegistrationState.State.STATE_REGISTERED_HOME)))
            .containsExactly(SECURITY_STATE_AS_SECURE)
    }

    @Test
    fun modemCrashAndRestartReset() {
        val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
        val crashed = ModemCrash.ModemState.MODEM_STATE_CRASHED
        assertThat(run(SECURITY_STATE_AS_SECURE, Ev.modem(1, running, crashed))).containsExactly(SECURITY_STATE_NONE)
        assertThat(run(SECURITY_STATE_NAS_SECURE, Ev.modem(1, crashed, running))).containsExactly(SECURITY_STATE_NONE)
        assertThat(run(SECURITY_STATE_NAS_SECURE, Ev.modem(1, running, running)))
            .containsExactly(SECURITY_STATE_NAS_SECURE)
    }

    @Test
    fun aMonitoringGapMakesTheStateUnknown() {
        assertThat(run(SECURITY_STATE_AS_SECURE, Ev.gap(1))).containsExactly(null)
    }

    @Test
    fun unrelatedEventsChangeNothing() {
        assertThat(run(SECURITY_STATE_NAS_SECURE, Ev.cell(1))).containsExactly(SECURITY_STATE_NAS_SECURE)
    }
}
