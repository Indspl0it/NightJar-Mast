package dev.nightjar.mast.context.state

import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SecurityState

/**
 * The security state machine of one SIM.
 *
 * States, from low to high: `NONE`, `AUTH_IN_PROGRESS`, `NAS_SECURE`, `AS_SECURE`. Null means
 * unknown: at start and after a monitoring gap.
 *
 * Transitions:
 * - An authentication request moves `NONE` (or unknown) to `AUTH_IN_PROGRESS`. In a secure
 *   connection a new authentication keeps the state, because the old security context stays
 *   active until a new security mode command.
 * - An accepted NAS security mode command with a real integrity algorithm moves to `NAS_SECURE`.
 *   Null integrity (EIA0, NIA0) or no integrity algorithm is not secure and changes nothing.
 * - An accepted access-stratum security mode command moves `NAS_SECURE` to `AS_SECURE`. Before
 *   `NAS_SECURE` it changes nothing.
 * - On 2G, a ciphering indication with ciphering on moves to `AS_SECURE`, and one with ciphering
 *   off moves to `NONE`.
 * - An RRC connection release on 4G or 5G ends only the access-stratum security. The NAS security
 *   context stays for the idle phone (3GPP TS 33.401 and TS 33.501): the next connection runs only
 *   an access-stratum security mode command. So `AS_SECURE` drops to `NAS_SECURE`, and
 *   `NAS_SECURE` stays. An authentication that a release ends before its NAS security mode command
 *   established nothing, so `AUTH_IN_PROGRESS` drops to `NONE`. A suspend to the inactive state
 *   keeps the state.
 * - A release of a 2G connection resets to `NONE`: 2G has no NAS security context, and the next
 *   connection is plain until its ciphering indication.
 * - These reset to `NONE`: a detach, an authentication reject, a new attach request, a network
 *   type change to 2G (it waits for the 2G ciphering indication), a loss of registration, and a
 *   modem crash or restart.
 * - A monitoring gap resets to unknown, because events could be missing.
 */
object SecurityStateMachine {
    /**
     * Returns the security state after [event], given the state [current] before it.
     *
     * @param servingNetType the serving network type of the SIM before [event], or null when it is
     *   not known. It decides only for a connection release that does not name its network type.
     */
    fun next(current: SecurityState?, event: NormalizedEvent, servingNetType: NetType? = null): SecurityState? {
        event.nas_procedure_observed?.let { return onNasProcedure(current, it) }
        event.security_mode_observed?.let { return onSecurityMode(current, it) }
        event.rrc_event_observed?.let { return onRrcEvent(current, it, servingNetType) }
        event.net_type_changed?.let {
            return if (it.to_net_type == NetType.NET_TYPE_GSM && it.from_net_type != NetType.NET_TYPE_GSM) {
                SecurityState.SECURITY_STATE_NONE
            } else {
                current
            }
        }
        event.registration_state?.let {
            return if (it.state in REGISTRATION_LOSS) SecurityState.SECURITY_STATE_NONE else current
        }
        event.modem_crash?.let { return if (isModemRestart(it)) SecurityState.SECURITY_STATE_NONE else current }
        event.monitoring_gap?.let { return null }
        return current
    }

    private fun onNasProcedure(current: SecurityState?, nas: NasProcedureObserved): SecurityState? =
        when (nas.procedure) {
            NasProcedureObserved.Procedure.PROCEDURE_AUTH_REQUEST ->
                if (current == null || current == SecurityState.SECURITY_STATE_NONE) {
                    SecurityState.SECURITY_STATE_AUTH_IN_PROGRESS
                } else {
                    current
                }
            NasProcedureObserved.Procedure.PROCEDURE_AUTH_REJECT,
            NasProcedureObserved.Procedure.PROCEDURE_ATTACH_REQUEST,
            NasProcedureObserved.Procedure.PROCEDURE_DETACH_UE,
            NasProcedureObserved.Procedure.PROCEDURE_DETACH_NW,
            -> SecurityState.SECURITY_STATE_NONE
            else -> current
        }

    private fun onSecurityMode(current: SecurityState?, smc: SecurityModeObserved): SecurityState? {
        if (smc.layer in GERAN_LAYERS || smc.net_type == NetType.NET_TYPE_GSM) {
            return when (smc.ciphering_on) {
                true -> SecurityState.SECURITY_STATE_AS_SECURE
                false -> SecurityState.SECURITY_STATE_NONE
                null -> current
            }
        }
        if (!smc.accepted) return current
        return when (smc.layer) {
            Layer.LAYER_NAS ->
                if (smc.int_alg in REAL_INTEGRITY) {
                    if (current == SecurityState.SECURITY_STATE_AS_SECURE) {
                        current
                    } else {
                        SecurityState.SECURITY_STATE_NAS_SECURE
                    }
                } else {
                    current
                }
            Layer.LAYER_AS ->
                if (current in NAS_OR_HIGHER) {
                    SecurityState.SECURITY_STATE_AS_SECURE
                } else {
                    current
                }
            else -> current
        }
    }

    private fun onRrcEvent(current: SecurityState?, rrc: RrcEventObserved, servingNetType: NetType?): SecurityState? {
        if (rrc.kind != RrcEventObserved.Kind.KIND_CONNECTION_RELEASE) return current
        val releaseNetType = rrc.net_type.takeUnless { it == NetType.NET_TYPE_UNSPECIFIED } ?: servingNetType
        if (releaseNetType == NetType.NET_TYPE_GSM) return SecurityState.SECURITY_STATE_NONE
        return when (current) {
            SecurityState.SECURITY_STATE_AS_SECURE -> SecurityState.SECURITY_STATE_NAS_SECURE
            SecurityState.SECURITY_STATE_AUTH_IN_PROGRESS -> SecurityState.SECURITY_STATE_NONE
            // NAS_SECURE and NONE stay. An unknown state stays unknown: a release proves nothing.
            else -> current
        }
    }

    /** True when the modem crashed, stopped, or started again after a crash or stop. */
    fun isModemRestart(crash: ModemCrash): Boolean {
        val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
        return when (crash.to_state) {
            ModemCrash.ModemState.MODEM_STATE_CRASHED, ModemCrash.ModemState.MODEM_STATE_OFFLINE -> true
            running -> crash.from_state != running
            else -> false
        }
    }

    /** Registration states in which the SIM has no normal registration. */
    val REGISTRATION_LOSS: Set<RegistrationState.State> = setOf(
        RegistrationState.State.STATE_SEARCHING,
        RegistrationState.State.STATE_DENIED,
        RegistrationState.State.STATE_LIMITED_SERVICE,
        RegistrationState.State.STATE_EMERGENCY_ONLY,
        RegistrationState.State.STATE_NO_SERVICE,
        RegistrationState.State.STATE_DEREGISTERED,
    )

    private val NAS_OR_HIGHER = setOf(SecurityState.SECURITY_STATE_NAS_SECURE, SecurityState.SECURITY_STATE_AS_SECURE)

    private val GERAN_LAYERS = setOf(Layer.LAYER_GSM_RR, Layer.LAYER_GSM_MM, Layer.LAYER_GPRS_LLC)

    private val REAL_INTEGRITY = setOf(
        IntegrityAlg.INTEGRITY_ALG_EIA1,
        IntegrityAlg.INTEGRITY_ALG_EIA2,
        IntegrityAlg.INTEGRITY_ALG_EIA3,
        IntegrityAlg.INTEGRITY_ALG_NIA1,
        IntegrityAlg.INTEGRITY_ALG_NIA2,
        IntegrityAlg.INTEGRITY_ALG_NIA3,
        IntegrityAlg.INTEGRITY_ALG_UIA1,
        IntegrityAlg.INTEGRITY_ALG_UIA2,
    )
}
