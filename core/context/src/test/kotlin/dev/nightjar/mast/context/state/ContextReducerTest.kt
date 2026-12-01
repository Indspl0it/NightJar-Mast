package dev.nightjar.mast.context.state

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityState
import nightjar.contract.v1.SimChanged
import org.junit.Test

class ContextReducerTest {
    private val reducer = ContextReducer()
    private val sim0 = SimSlot(0)
    private val home = RegistrationState.State.STATE_REGISTERED_HOME
    private val noService = RegistrationState.State.STATE_NO_SERVICE
    private val t = 10 * MINUTE_NS

    private fun reduceAll(vararg events: NormalizedEvent, start: ContextRecord = ContextRecord(sim0)): ContextRecord =
        events.fold(start) { record, event -> reducer.reduce(record, event) }

    @Test
    fun aServingCellSetsCellFieldsPlmnAndSignal() {
        val record = reduceAll(Ev.cell(t, rsrp = -97, sinr = 9))

        assertThat(record.servingPlmn?.value).isEqualTo(Plmn("001", "01"))
        assertThat(record.countryMcc?.value).isEqualTo("001")
        assertThat(record.netType?.value).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(record.tac?.value).isEqualTo(4660L)
        assertThat(record.arfcn?.value).isEqualTo(1300)
        assertThat(record.band?.value).isEqualTo("B3")
        assertThat(record.rsrpDbm?.value).isEqualTo(-97)
        assertThat(record.sinrDb?.value).isEqualTo(9.0)
        assertThat(record.signalHistory).hasSize(1)
        assertThat(record.lastEventNs).isEqualTo(t)
    }

    @Test
    fun aNeighbourCellChangesNothing() {
        val start = ContextRecord(sim0)
        assertThat(reducer.reduce(start, Ev.cell(t, serving = false))).isSameInstanceAs(start)
    }

    @Test
    fun absentAndOutOfRangeSignalKeepsTheOldValue() {
        val record = reduceAll(
            Ev.cell(t, rsrp = -90, sinr = 10),
            Ev.cell(t + MINUTE_NS, rsrp = Int.MIN_VALUE, sinr = 99),
        )

        assertThat(record.rsrpDbm).isEqualTo(Stamped(-90, t))
        assertThat(record.sinrDb).isEqualTo(Stamped(10.0, t))
    }

    @Test
    fun anEventForTheOtherSimChangesNothing() {
        val start = ContextRecord(sim0)
        assertThat(reducer.reduce(start, Ev.cell(t, sim = 1))).isSameInstanceAs(start)
    }

    @Test
    fun registrationSetsStateRoamingAndCountry() {
        val roaming = RegistrationState.State.STATE_REGISTERED_ROAMING
        val record = reduceAll(Ev.registration(t, roaming, mcc = "001", mnc = "001"))

        assertThat(record.registrationState?.value).isEqualTo(roaming)
        assertThat(record.roaming?.value).isTrue()
        assertThat(record.servingPlmn?.value).isEqualTo(Plmn("001", "001"))
    }

    @Test
    fun anUnknownRegistrationStateChangesNothing() {
        val start = ContextRecord(sim0)
        val event = Ev.registration(t, RegistrationState.State.STATE_UNSPECIFIED)
        assertThat(reducer.reduce(start, event)).isSameInstanceAs(start)
    }

    @Test
    fun aMalformedPlmnIsIgnored() {
        val record = reduceAll(Ev.registration(t, home, mcc = "0x1", mnc = ""))

        assertThat(record.servingPlmn).isNull()
        assertThat(record.registrationState?.value).isEqualTo(home)
    }

    @Test
    fun disconnectionHistoryCountsAndKeepsTheLastLongOne() {
        val record = reduceAll(
            Ev.registration(t, home),
            Ev.registration(t + SECOND_NS, noService),
            Ev.registration(t + 2 * SECOND_NS, RegistrationState.State.STATE_SEARCHING),
            Ev.registration(t + 31 * MINUTE_NS + SECOND_NS, home),
            Ev.registration(t + 31 * MINUTE_NS + 9 * SECOND_NS, noService),
            Ev.registration(t + 31 * MINUTE_NS + 14 * SECOND_NS, home),
        )

        val history = record.disconnectionHistory(t + 31 * MINUTE_NS + 15 * SECOND_NS)
        assertThat(history.disconnectsLastHour).isEqualTo(2)
        // The 31-minute loss is long; the 5-second loss after it is not.
        assertThat(history.lastLongDisconnectEndNs).isEqualTo(t + 31 * MINUTE_NS + SECOND_NS)
        assertThat(history.lastLongDisconnectDurationNs).isEqualTo(31 * MINUTE_NS)
        assertThat(record.disconnected).isFalse()
    }

    @Test
    fun aDisconnectionShorterThan30MinutesIsNotLong() {
        val record = reduceAll(
            Ev.registration(t, home),
            Ev.registration(t + SECOND_NS, noService),
            Ev.registration(t + 30 * MINUTE_NS, home),
        )

        val history = record.disconnectionHistory(t + 30 * MINUTE_NS + SECOND_NS)
        assertThat(history.disconnectsLastHour).isEqualTo(1)
        assertThat(history.lastLongDisconnectEndNs).isNull()
    }

    @Test
    fun anOpenDisconnectionIsShown() {
        val record = reduceAll(Ev.registration(t, home), Ev.registration(t + SECOND_NS, noService))

        assertThat(record.disconnected).isTrue()
        assertThat(record.disconnectionHistory(t + 2 * SECOND_NS).disconnectsLastHour).isEqualTo(1)
    }

    @Test
    fun disconnectionsOlderThanOneHourLeaveTheCount() {
        val record = reduceAll(
            Ev.registration(t, noService),
            Ev.registration(t + SECOND_NS, home),
            Ev.registration(t + 70 * MINUTE_NS, home),
        )

        assertThat(record.disconnects).isEmpty()
        assertThat(record.disconnectionHistory(t + 70 * MINUTE_NS).disconnectsLastHour).isEqualTo(0)
    }

    @Test
    fun theDisconnectionListIsBounded() {
        var record = ContextRecord(sim0)
        repeat(ContextTiming.MAX_DISCONNECTS + 10) { i ->
            record = reducer.reduce(record, Ev.registration(t + i * 2 * SECOND_NS, noService))
            record = reducer.reduce(record, Ev.registration(t + (i * 2 + 1) * SECOND_NS, home))
        }

        assertThat(record.disconnects).hasSize(ContextTiming.MAX_DISCONNECTS)
        assertThat(record.droppedDisconnects).isEqualTo(10L)
    }

    @Test
    fun rejectProtectionIsKnownOnlyWhenTheModemSaysSo() {
        val protectedReject = RejectReceived.Protection.PROTECTION_PROTECTED
        val unprotected = RejectReceived.Protection.PROTECTION_UNPROTECTED
        val unknown = RejectReceived.Protection.PROTECTION_UNSPECIFIED

        assertThat(reduceAll(Ev.reject(1, unprotected)).lastReject?.protection).isEqualTo(RejectProtection.UNPROTECTED)
        assertThat(reduceAll(Ev.reject(1, unknown, legacy = true)).lastReject?.protection)
            .isEqualTo(RejectProtection.PROTECTED)
        assertThat(reduceAll(Ev.reject(1, unknown)).lastReject?.protection).isNull()
        assertThat(reduceAll(Ev.reject(1, protectedReject, cause = 0)).lastReject?.cause).isNull()
    }

    @Test
    fun negotiatedAlgorithmsAreKeptPerLayerAndNetworkType() {
        val record = reduceAll(
            Ev.cell(t),
            Ev.nasSmc(t + 1, integrity = IntegrityAlg.INTEGRITY_ALG_EIA1),
            Ev.asSmc(t + 2, cipher = CipherAlg.CIPHER_ALG_EEA0),
        )

        assertThat(record.algorithmsFor(Layer.LAYER_NAS, t + 3)?.integrity).isEqualTo(IntegrityAlg.INTEGRITY_ALG_EIA1)
        assertThat(record.algorithmsFor(Layer.LAYER_AS, t + 3)?.cipher).isEqualTo(CipherAlg.CIPHER_ALG_EEA0)
        assertThat(record.toSimContext(t + 3).algorithms.cipher).isEqualTo(CipherAlg.CIPHER_ALG_EEA0)
    }

    @Test
    fun theAlgorithmMapIsBounded() {
        var record = ContextRecord(sim0)
        val template = Ev.nasSmc(0)
        val types = NetType.entries.filter { it != NetType.NET_TYPE_UNSPECIFIED }
        val layers = Layer.entries.filter { it != Layer.LAYER_UNSPECIFIED }
        for ((i, type) in types.withIndex()) {
            for (layer in layers) {
                val smc = template.security_mode_observed!!.copy(layer = layer, net_type = type)
                record = reducer.reduce(record, template.copy(ts_elapsed_ns = t + i, security_mode_observed = smc))
            }
        }

        assertThat(record.algorithms.size).isAtMost(ContextTiming.MAX_ALGORITHM_ENTRIES)
    }

    @Test
    fun securityStateIsTrackedInTheRecord() {
        val record = reduceAll(Ev.authRequest(t), Ev.nasSmc(t + 1), Ev.asSmc(t + 2))

        assertThat(record.securityState).isEqualTo(Stamped(SecurityState.SECURITY_STATE_AS_SECURE, t + 2))
    }

    @Test
    fun aCellReportOn2gResetsSecurity() {
        val record = reduceAll(
            Ev.cell(t),
            Ev.authRequest(t + 1),
            Ev.nasSmc(t + 2),
            Ev.asSmc(t + 3),
            Ev.cell(t + 4, netType = NetType.NET_TYPE_GSM),
        )

        assertThat(record.securityState?.value).isEqualTo(SecurityState.SECURITY_STATE_NONE)
        assertThat(record.lastHighNetTypeLossNs).isEqualTo(t + 4)
    }

    @Test
    fun ownNetworkTypeChangesOpenTheSelfInducedWindow() {
        val lte = NetType.NET_TYPE_LTE
        val gsm = NetType.NET_TYPE_GSM
        val committed = EnforcementEvent.Phase.PHASE_COMMITTED
        val record = reduceAll(
            Ev.netType(t, lte, gsm, reason = NetTypeChanged.Reason.REASON_RESELECTION),
            Ev.netType(t + SECOND_NS, gsm, lte, reason = NetTypeChanged.Reason.REASON_USER_POLICY),
            Ev.enforcement(t + 2 * SECOND_NS, "block_2g", committed),
            Ev.enforcement(t + 3 * SECOND_NS, "block_2g", EnforcementEvent.Phase.PHASE_BEGIN),
            Ev.enforcement(t + 4 * SECOND_NS, "other_action", committed),
        )

        assertThat(record.ownNetTypeChanges.map { it.source })
            .containsExactly(OwnChangeSource.USER, OwnChangeSource.NIGHTJAR).inOrder()
        assertThat(record.selfInducedNetTypeChange(30 * SECOND_NS, t + 20 * SECOND_NS)).isTrue()
        assertThat(record.selfInducedNetTypeChange(30 * SECOND_NS, t + 40 * SECOND_NS)).isFalse()
    }

    @Test
    fun attachTriggersAreRecorded() {
        val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
        val crashed = ModemCrash.ModemState.MODEM_STATE_CRASHED

        assertThat(reduceAll(Ev.cell(SECOND_NS)).lastAttachTrigger?.value).isEqualTo(AttachTrigger.BOOT)
        assertThat(reduceAll(Ev.cell(t)).lastAttachTrigger).isNull()
        assertThat(reduceAll(Ev.radio(t, airplane = false, on = true)).lastAttachTrigger?.value)
            .isEqualTo(AttachTrigger.AIRPLANE_OFF)
        assertThat(reduceAll(Ev.radio(t, airplane = true, on = false)).lastAttachTrigger).isNull()
        assertThat(reduceAll(Ev.sim(t, SimChanged.Change.CHANGE_INSERTED)).lastAttachTrigger?.value)
            .isEqualTo(AttachTrigger.SIM_INSERTED)
        assertThat(reduceAll(Ev.modem(t, crashed, running)).lastAttachTrigger?.value)
            .isEqualTo(AttachTrigger.MODEM_RESTART)
    }

    @Test
    fun staleValuesReadAsUnknown() {
        val record = reduceAll(Ev.cell(t))
        val later = t + ContextTiming.STALE_AFTER_NS + 1

        val context = record.toSimContext(later)
        assertThat(context.cellKey).isNull()
        assertThat(context.netType).isNull()
        assertThat(context.twoGPresence).isEqualTo(TwoGPresence.NOT_LEARNED)
        assertThat(context.familiarity.familiarArea).isFalse()
    }

    @Test
    fun theOtherSimSummaryIsIncluded() {
        val other = reducer.reduce(ContextRecord(SimSlot(1)), Ev.registration(t, home, sim = 1))
        val context = ContextRecord(sim0).toSimContext(t, other)

        assertThat(context.otherSim?.sim).isEqualTo(SimSlot(1))
        assertThat(context.otherSim?.registrationState).isEqualTo(home)
        assertThat(ContextRecord(sim0).toSimContext(t, ContextRecord(sim0)).otherSim).isNull()
    }

    @Test
    fun homePlmnIsKeptInTheRecordForAnalyzers() {
        val record = reducer.withHomePlmn(ContextRecord(sim0), Plmn("001", "01"))
        assertThat(record.toSimContext(0).homePlmn).isEqualTo(Plmn("001", "01"))
    }
}
