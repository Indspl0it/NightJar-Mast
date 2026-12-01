package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityState
import org.junit.Test
import kotlin.test.assertFailsWith

class SimContextTest {

    @Test
    fun simContextHoldsEveryField() {
        val context = testSimContext()

        assertThat(context.sim).isEqualTo(SimSlot(0))
        assertThat(context.homePlmn).isEqualTo(TEST_PLMN)
        assertThat(context.servingPlmn).isEqualTo(TEST_PLMN)
        assertThat(context.netType).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(context.cellKey).isEqualTo(TEST_CELL)
        assertThat(context.tac).isEqualTo(1L)
        assertThat(context.arfcn).isEqualTo(1300)
        assertThat(context.band).isEqualTo("B3")
        assertThat(context.rsrpDbm).isEqualTo(-95)
        assertThat(context.sinrDb).isEqualTo(12.5)
        assertThat(context.roaming).isFalse()
        assertThat(context.countryMcc).isEqualTo("001")
        assertThat(context.twoGPresence).isEqualTo(TwoGPresence.NOT_LEARNED)
        assertThat(context.securityState).isEqualTo(SecurityState.SECURITY_STATE_AS_SECURE)
        assertThat(context.algorithms.cipher).isEqualTo(CipherAlg.CIPHER_ALG_EEA2)
        assertThat(context.algorithms.integrity).isEqualTo(IntegrityAlg.INTEGRITY_ALG_EIA2)
        assertThat(context.registrationState).isEqualTo(RegistrationState.State.STATE_REGISTERED_HOME)
        assertThat(context.lastReject?.cause).isEqualTo(15)
        assertThat(context.lastReject?.isProtected).isFalse()
        assertThat(context.lastReject?.procedure).isEqualTo(RejectReceived.Procedure.PROCEDURE_TAU)
        assertThat(context.disconnectionHistory.lastLongDisconnectEndNs).isNull()
        assertThat(context.disconnectionHistory.disconnectsLastHour).isEqualTo(0)
        assertThat(context.familiarity.cellDaysSeen).isEqualTo(4)
        assertThat(context.familiarity.familiarArea).isTrue()
        assertThat(context.otherSim).isNull()
    }

    @Test
    fun otherSimSummaryIsAvailable() {
        val other = SimContextSummary(
            sim = SimSlot(1),
            servingPlmn = TEST_PLMN,
            netType = NetType.NET_TYPE_NR_SA,
            cellKey = null,
            securityState = SecurityState.SECURITY_STATE_NAS_SECURE,
            registrationState = RegistrationState.State.STATE_REGISTERED_HOME,
            roaming = false,
        )

        assertThat(testSimContext(otherSim = other).otherSim).isEqualTo(other)
    }

    @Test
    fun otherSimCannotBeTheSameSlot() {
        val same = SimContextSummary(
            sim = SimSlot(0),
            servingPlmn = null,
            netType = null,
            cellKey = null,
            securityState = null,
            registrationState = null,
            roaming = false,
        )

        assertFailsWith<IllegalArgumentException> { testSimContext(otherSim = same) }
    }

    @Test
    fun suspectCellsAreUnknownByDefaultAndBounded() {
        assertThat(testSimContext().suspectCells).isNull()
        val cells = (1..SimContext.MAX_SUSPECT_CELLS).map { CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = it.toLong()) }.toSet()
        assertThat(testSimContext().copy(suspectCells = cells).suspectCells).hasSize(SimContext.MAX_SUSPECT_CELLS)
        assertThat(testSimContext().copy(suspectCells = emptySet()).suspectCells).isEmpty()
        val tooMany = cells + CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 999)
        assertFailsWith<IllegalArgumentException> { testSimContext().copy(suspectCells = tooMany) }
    }

    @Test
    fun contextAndSummaryRejectTheDeviceSlot() {
        assertFailsWith<IllegalArgumentException> { testSimContext().copy(sim = SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> {
            SimContextSummary(
                sim = SimSlot.DEVICE,
                servingPlmn = null,
                netType = null,
                cellKey = null,
                securityState = null,
                registrationState = null,
                roaming = false,
            )
        }
    }

    @Test
    fun twoGPresenceSerialisesAsLowerSnakeCase() {
        val descriptor = TwoGPresence.serializer().descriptor
        assertThat(TwoGPresence.entries.map { descriptor.getElementName(it.ordinal) })
            .containsExactly("two_g_normal_here", "not_learned").inOrder()
        TwoGPresence.entries.forEach { assertThat(descriptor.getElementName(it.ordinal)).isEqualTo(it.id) }
    }

    @Test
    fun unknownValuesAreNull() {
        val unknown = testSimContext().copy(
            homePlmn = null,
            servingPlmn = null,
            netType = null,
            securityState = null,
            algorithms = NegotiatedAlgorithms(cipher = null, integrity = null),
            registrationState = null,
            lastReject = LastReject(cause = 15, isProtected = false, procedure = null, tsElapsedNs = 500L),
        )

        assertThat(unknown.netType).isNull()
        assertThat(unknown.securityState).isNull()
        assertThat(unknown.registrationState).isNull()
        assertThat(unknown.algorithms.cipher).isNull()
        assertThat(unknown.algorithms.integrity).isNull()
        assertThat(unknown.lastReject?.procedure).isNull()
    }

    @Test
    fun unspecifiedContractValuesAreRejected() {
        val context = testSimContext()
        assertFailsWith<IllegalArgumentException> { context.copy(netType = NetType.NET_TYPE_UNSPECIFIED) }
        assertFailsWith<IllegalArgumentException> {
            context.copy(securityState = SecurityState.SECURITY_STATE_UNSPECIFIED)
        }
        assertFailsWith<IllegalArgumentException> {
            context.copy(registrationState = RegistrationState.State.STATE_UNSPECIFIED)
        }
        assertFailsWith<IllegalArgumentException> {
            NegotiatedAlgorithms(CipherAlg.CIPHER_ALG_UNSPECIFIED, IntegrityAlg.INTEGRITY_ALG_EIA2)
        }
        assertFailsWith<IllegalArgumentException> {
            NegotiatedAlgorithms(CipherAlg.CIPHER_ALG_EEA2, IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED)
        }
        assertFailsWith<IllegalArgumentException> {
            LastReject(15, false, RejectReceived.Procedure.PROCEDURE_UNSPECIFIED, 500L)
        }
        assertFailsWith<IllegalArgumentException> {
            SimContextSummary(
                sim = SimSlot(1),
                servingPlmn = null,
                netType = NetType.NET_TYPE_UNSPECIFIED,
                cellKey = null,
                securityState = null,
                registrationState = null,
                roaming = false,
            )
        }
    }

    @Test
    fun nullCipherIsUnknownAndNullCipheringIsAKnownValue() {
        val unknown = NegotiatedAlgorithms(cipher = null, integrity = null)
        val cipheringOff = NegotiatedAlgorithms(CipherAlg.CIPHER_ALG_EEA0, IntegrityAlg.INTEGRITY_ALG_EIA0)

        assertThat(unknown.cipher).isNull()
        assertThat(cipheringOff.cipher).isEqualTo(CipherAlg.CIPHER_ALG_EEA0)
        assertThat(cipheringOff).isNotEqualTo(unknown)
    }

    @Test
    fun knownOrNullMapsUnspecifiedToNull() {
        assertThat(NetType.NET_TYPE_UNSPECIFIED.knownOrNull()).isNull()
        assertThat(CipherAlg.CIPHER_ALG_UNSPECIFIED.knownOrNull()).isNull()
        assertThat(IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED.knownOrNull()).isNull()
        assertThat(SecurityState.SECURITY_STATE_UNSPECIFIED.knownOrNull()).isNull()
        assertThat(RegistrationState.State.STATE_UNSPECIFIED.knownOrNull()).isNull()
        assertThat(RejectReceived.Procedure.PROCEDURE_UNSPECIFIED.knownOrNull()).isNull()

        val missing: CipherAlg? = null
        assertThat(missing.knownOrNull()).isNull()

        assertThat(NetType.NET_TYPE_LTE.knownOrNull()).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(CipherAlg.CIPHER_ALG_EEA0.knownOrNull()).isEqualTo(CipherAlg.CIPHER_ALG_EEA0)
        assertThat(CipherAlg.CIPHER_ALG_NOT_SIGNALLED.knownOrNull())
            .isEqualTo(CipherAlg.CIPHER_ALG_NOT_SIGNALLED)
    }

    @Test
    fun homeAndServingNetworkUseTheDeviceLayerPlmn() {
        val plmn: Plmn? = testSimContext().servingPlmn
        assertThat(plmn.toString()).isEqualTo("001-01")
    }
}
