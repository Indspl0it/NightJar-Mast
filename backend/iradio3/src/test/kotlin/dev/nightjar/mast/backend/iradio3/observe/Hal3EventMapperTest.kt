package dev.nightjar.mast.backend.iradio3.observe

import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.SecurityState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Hal3EventMapperTest {

    private fun update(event: Int, encryption: Int, integrity: Int, emergency: Boolean = false) =
        SecurityAlgorithmReport(
            subscriptionId = 1,
            elapsedNanos = 1_000L,
            wallMs = 2_000L,
            connectionEvent = event,
            encryption = encryption,
            integrity = integrity,
            unprotectedEmergency = emergency,
        )

    private fun disclosure(identifier: Int, message: Int) =
        IdentifierDisclosureReport(subscriptionId = 1, elapsedNanos = 1_000L, wallMs = 2_000L, identifier = identifier, protocolMessage = message, emergency = false)

    @Test
    fun lteNasUpdateGivesLayerNetworkTypeAndAlgorithms() {
        val body = Hal3EventMapper.securityMode(update(event = 4, encryption = 43, integrity = 43))!!

        assertEquals(Layer.LAYER_NAS, body.layer)
        assertEquals(NetType.NET_TYPE_LTE, body.net_type)
        assertEquals(CipherAlg.CIPHER_ALG_EEA2, body.enc_alg)
        assertEquals(IntegrityAlg.INTEGRITY_ALG_EIA2, body.int_alg)
        assertNull(body.ciphering_on)
        assertTrue(body.accepted)
    }

    @Test
    fun nullAlgorithmsOn5gStandaloneAreKept() {
        val body = Hal3EventMapper.securityMode(update(event = 10, encryption = 55, integrity = 55))!!

        assertEquals(NetType.NET_TYPE_NR_SA, body.net_type)
        assertEquals(CipherAlg.CIPHER_ALG_NEA0, body.enc_alg)
        assertEquals(IntegrityAlg.INTEGRITY_ALG_NIA0, body.int_alg)
    }

    @Test
    fun gsmWithoutCipheringSetsCipheringOff() {
        val body = Hal3EventMapper.securityMode(update(event = 0, encryption = 0, integrity = 0))!!

        assertEquals(Layer.LAYER_GSM_RR, body.layer)
        assertEquals(CipherAlg.CIPHER_ALG_A5_0, body.enc_alg)
        assertEquals(false, body.ciphering_on)
        assertEquals(IntegrityAlg.INTEGRITY_ALG_NOT_SIGNALLED, body.int_alg)
        assertTrue(body.cs_domain)
    }

    @Test
    fun gprsWithGea3SetsCipheringOn() {
        val body = Hal3EventMapper.securityMode(update(event = 1, encryption = 17, integrity = 17))!!

        assertEquals(Layer.LAYER_GPRS_LLC, body.layer)
        assertEquals(CipherAlg.CIPHER_ALG_GEA3, body.enc_alg)
        assertEquals(true, body.ciphering_on)
        assertFalse(body.cs_domain)
    }

    @Test
    fun unknownAlgorithmStaysUnknownAndNeverReadsAsNull() {
        val body = Hal3EventMapper.securityMode(update(event = 5, encryption = 113, integrity = 114))!!

        assertEquals(CipherAlg.CIPHER_ALG_UNSPECIFIED, body.enc_alg)
        assertEquals(IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED, body.int_alg)
    }

    @Test
    fun unknownGsmAlgorithmLeavesCipheringUnset() {
        assertNull(Hal3EventMapper.securityMode(update(event = 0, encryption = 124, integrity = 0))!!.ciphering_on)
    }

    @Test
    fun fiveGAccessStratumLeavesTheNetworkTypeUnknown() {
        assertEquals(NetType.NET_TYPE_UNSPECIFIED, Hal3EventMapper.securityMode(update(event = 11, encryption = 57, integrity = 57))!!.net_type)
    }

    @Test
    fun imsAndUnknownConnectionsGiveNoBody() {
        assertNull(Hal3EventMapper.securityMode(update(event = 6, encryption = 69, integrity = 70)))
        assertNull(Hal3EventMapper.securityMode(update(event = 99, encryption = 43, integrity = 43)))
        assertNull(Hal3EventMapper.securityMode(update(event = -1, encryption = 43, integrity = 43)))
    }

    @Test
    fun unprotectedEmergencySetsTheEmergencyBearer() {
        assertTrue(Hal3EventMapper.securityMode(update(event = 5, encryption = 41, integrity = 41, emergency = true))!!.emergency_bearer)
    }

    @Test
    fun imsiInAttachRequestGivesAnUnprotectedLteIdentityRequest() {
        val body = Hal3EventMapper.identityRequest(disclosure(identifier = 1, message = 1))

        assertEquals(IdentityType.IDENTITY_TYPE_IMSI, body.identity_type)
        assertFalse(body.protected_)
        assertEquals(SecurityState.SECURITY_STATE_NONE, body.security_state)
        assertEquals(NetType.NET_TYPE_LTE, body.net_type)
        assertEquals(Layer.LAYER_NAS, body.layer)
        assertEquals(IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_ATTACH, body.procedure_context)
        assertTrue(body.responded)
    }

    @Test
    fun disclosureKindsAndMessagesMap() {
        assertEquals(IdentityType.IDENTITY_TYPE_IMEI, Hal3EventMapper.identityRequest(disclosure(2, 7)).identity_type)
        assertEquals(NetType.NET_TYPE_NR_SA, Hal3EventMapper.identityRequest(disclosure(2, 7)).net_type)
        assertEquals(IdentityType.IDENTITY_TYPE_SUCI, Hal3EventMapper.identityRequest(disclosure(3, 8)).identity_type)
        assertEquals(
            IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_LAU,
            Hal3EventMapper.identityRequest(disclosure(1, 5)).procedure_context,
        )
        assertEquals(
            IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_DETACHED,
            Hal3EventMapper.identityRequest(disclosure(1, 11)).procedure_context,
        )
        val unknown = Hal3EventMapper.identityRequest(disclosure(0, 0))
        assertEquals(IdentityType.IDENTITY_TYPE_UNSPECIFIED, unknown.identity_type)
        assertEquals(NetType.NET_TYPE_UNSPECIFIED, unknown.net_type)
    }
}
