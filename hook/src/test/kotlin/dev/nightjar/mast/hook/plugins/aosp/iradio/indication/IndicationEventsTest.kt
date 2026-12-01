package dev.nightjar.mast.hook.plugins.aosp.iradio.indication

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SecurityState
import nightjar.contract.v1.Source
import org.junit.Test

class IndicationEventsTest {
    private fun disclosure(identifier: Int, message: Int) =
        IndicationEvents.disclosure(
            DisclosureFields(identifier, message),
            sim = 1,
            seq = 4,
            elapsedNanos = 9,
            wallMillis = 7,
        )

    private fun algorithms(connection: Int, encryption: Int, integrity: Int, emergency: Boolean = false) =
        IndicationEvents.algorithms(AlgorithmFields(connection, encryption, integrity, emergency), 0, 1, 2, 3)

    @Test
    fun imsiInAttachRequestIsAnUnprotectedIdentity() {
        val event = disclosure(identifier = 1, message = 1)
        assertThat(event.source).isEqualTo(Source.SOURCE_HAL3)
        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
        assertThat(event.backend).isEqualTo("hook")
        assertThat(event.sim).isEqualTo(1)
        assertThat(event.seq).isEqualTo(4L)
        val body = event.identity_requested!!
        assertThat(body.identity_type).isEqualTo(IdentityType.IDENTITY_TYPE_IMSI)
        assertThat(body.protected_).isFalse()
        assertThat(body.security_state).isEqualTo(SecurityState.SECURITY_STATE_NONE)
        assertThat(body.layer).isEqualTo(Layer.LAYER_NAS)
        assertThat(body.procedure_context).isEqualTo(IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_ATTACH)
        // An attach request exists in GPRS and LTE, so the network type stays open.
        assertThat(body.net_type).isEqualTo(NetType.NET_TYPE_UNSPECIFIED)
    }

    @Test
    fun messageTypesThatNameOneNetworkGiveThatNetwork() {
        assertThat(disclosure(2, 4).identity_requested!!.net_type).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(disclosure(3, 7).identity_requested!!.net_type).isEqualTo(NetType.NET_TYPE_NR_SA)
        assertThat(disclosure(1, 5).identity_requested!!.procedure_context)
            .isEqualTo(IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_LAU)
        assertThat(disclosure(1, 10).identity_requested!!.procedure_context)
            .isEqualTo(IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_CONNECTED)
        assertThat(disclosure(1, 11).identity_requested!!.procedure_context)
            .isEqualTo(IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_DETACHED)
    }

    @Test
    fun unknownValuesStayUnspecified() {
        val body = disclosure(identifier = 99, message = 99).identity_requested!!
        assertThat(body.identity_type).isEqualTo(IdentityType.IDENTITY_TYPE_UNSPECIFIED)
        assertThat(body.procedure_context).isEqualTo(IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_UNSPECIFIED)
    }

    @Test
    fun nullCipherAndIntegrityOnLteNas() {
        val body = algorithms(connection = 4, encryption = 41, integrity = 41)!!.security_mode_observed!!
        assertThat(body.layer).isEqualTo(Layer.LAYER_NAS)
        assertThat(body.net_type).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(body.enc_alg).isEqualTo(CipherAlg.CIPHER_ALG_EEA0)
        assertThat(body.int_alg).isEqualTo(IntegrityAlg.INTEGRITY_ALG_EIA0)
        assertThat(body.anomaly).isEqualTo(SecurityModeObserved.Anomaly.ANOMALY_NULL_INT_AND_CIPH)
        assertThat(body.ciphering_on).isNull()
        assertThat(body.accepted).isTrue()
    }

    @Test
    fun strongAlgorithmsOn5gAs() {
        val body = algorithms(connection = 11, encryption = 57, integrity = 57)!!.security_mode_observed!!
        assertThat(body.layer).isEqualTo(Layer.LAYER_AS)
        assertThat(body.net_type).isEqualTo(NetType.NET_TYPE_NR_SA)
        assertThat(body.enc_alg).isEqualTo(CipherAlg.CIPHER_ALG_NEA2)
        assertThat(body.int_alg).isEqualTo(IntegrityAlg.INTEGRITY_ALG_NIA2)
        assertThat(body.anomaly).isEqualTo(SecurityModeObserved.Anomaly.ANOMALY_NONE)
    }

    @Test
    fun gsmCipheringState() {
        val a52 = algorithms(connection = 0, encryption = 2, integrity = 113)!!.security_mode_observed!!
        assertThat(a52.layer).isEqualTo(Layer.LAYER_GSM_RR)
        assertThat(a52.cs_domain).isTrue()
        assertThat(a52.ciphering_on).isTrue()
        assertThat(a52.anomaly).isEqualTo(SecurityModeObserved.Anomaly.ANOMALY_INSECURE_A5_2)
        val a50 = algorithms(connection = 0, encryption = 0, integrity = 113)!!.security_mode_observed!!
        assertThat(a50.ciphering_on).isFalse()
        val gea0 = algorithms(connection = 1, encryption = 14, integrity = 113)!!.security_mode_observed!!
        assertThat(gea0.layer).isEqualTo(Layer.LAYER_GPRS_LLC)
        assertThat(gea0.ciphering_on).isFalse()
    }

    @Test
    fun unknownCipherLeavesEverythingOpen() {
        val body = algorithms(connection = 0, encryption = 113, integrity = 113)!!.security_mode_observed!!
        assertThat(body.enc_alg).isEqualTo(CipherAlg.CIPHER_ALG_UNSPECIFIED)
        assertThat(body.ciphering_on).isNull()
        assertThat(body.anomaly).isEqualTo(SecurityModeObserved.Anomaly.ANOMALY_UNSPECIFIED)
    }

    @Test
    fun imsConnectionsGiveNoEvent() {
        for (connection in listOf(6, 7, 8, 9, 12, 13, 14, 15, 16, -1)) {
            assertThat(algorithms(connection, 43, 43)).isNull()
        }
    }

    @Test
    fun unprotectedEmergencyIsMarkedOnTheBearer() {
        val event = algorithms(connection = 5, encryption = 41, integrity = 41, emergency = true)!!
        assertThat(event.security_mode_observed!!.emergency_bearer).isTrue()
        assertThat(algorithms(connection = 5, encryption = 41, integrity = 41)!!.security_mode_observed!!.emergency_bearer).isFalse()
    }

    @Test
    fun negativeSimBecomesUnknown() {
        val fields = DisclosureFields(1, 1)
        val event = IndicationEvents.disclosure(fields, sim = -5, seq = 1, elapsedNanos = -3, wallMillis = 0)
        assertThat(event.sim).isEqualTo(IndicationEvents.UNKNOWN_SIM)
        assertThat(event.ts_elapsed_ns).isEqualTo(0L)
    }
}
