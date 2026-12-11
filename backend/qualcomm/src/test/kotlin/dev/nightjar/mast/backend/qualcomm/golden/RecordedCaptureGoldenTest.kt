package dev.nightjar.mast.backend.qualcomm.golden

import dev.nightjar.mast.backend.qualcomm.observe.QualcommObservationProvider
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Replays the bridge output for the masked reference records of five captures through the
 * Qualcomm provider and checks the exact event list of each capture.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecordedCaptureGoldenTest {
    private val rows = GoldenEvents.load()

    /** A proven map row and the event that shows it fired. */
    private data class ProvenRow(val rule: String, val body: String, val fields: Map<String, String>)

    private fun TestScope.replay(capture: String, expected: List<GoldenRow>): List<GoldenRow> {
        val bridge = GoldenBridge()
        val provider = QualcommObservationProvider(bridge, backgroundScope)
        val got = ArrayList<NormalizedEvent>()
        backgroundScope.launch { provider.events().collect { got += it } }
        testScheduler.runCurrent()
        backgroundScope.launch {
            provider.start(ObservationConfig(maskSet = MaskSet.BASELINE))
            for (batch in expected.map(GoldenEvents::toEvent).chunked(GoldenBridge.BATCH_SIZE)) bridge.sendBatch(batch)
        }
        testScheduler.runCurrent()
        return got.map { GoldenEvents.render(capture, it) }
    }

    @Test
    fun theGoldenFileHoldsAllFiveCaptures() {
        assertEquals(CAPTURES, rows.map { it.stream }.toSet())
        assertEquals(EVENT_COUNT, rows.size)
        assertTrue(rows.all { it.backend == "qualcomm" && it.source == "SOURCE_F3" })
        // A proven map rule gives medium confidence. A pending rule gives low confidence, so its
        // events never count as verdict-grade.
        assertTrue(rows.all { it.confidence == "CONFIDENCE_MEDIUM" || it.confidence == "CONFIDENCE_LOW" })
    }

    @Test
    fun eachCaptureGivesExactlyItsEventsInBridgeOrder() = runTest {
        for (capture in CAPTURES.sorted()) {
            val expected = rows.filter { it.stream == capture }

            val got = replay(capture, expected)

            assertEquals(expected, got, "Events of $capture")
        }
    }

    @Test
    fun theSeqOfEachCaptureRisesWithoutGaps() {
        for (capture in CAPTURES) {
            val seqs = rows.filter { it.stream == capture }.map { it.seq }
            assertEquals((1L..seqs.size.toLong()).toList(), seqs, "Seq of $capture")
        }
    }

    @Test
    fun everyProvenRuleWithAVisibleResultHasAnEvent() {
        for (row in PROVEN) {
            val hit = rows.any { it.body == row.body && row.fields.all { (key, value) -> it.fields[key] == value } }
            assertTrue(hit, "No golden event for the proven rule ${row.rule}")
        }
    }

    @Test
    fun theBenignIntegrityCheckLinesNeverGiveANullAlgorithm() {
        for (row in rows) {
            assertTrue(row.fields["int_alg"] != "INTEGRITY_ALG_EIA0", "EIA0 at ${row.stream} seq ${row.seq}")
            assertTrue(row.fields["enc_alg"]?.endsWith("_NULL") != true, "Null cipher at ${row.stream} seq ${row.seq}")
        }
    }

    @Test
    fun noEventCarriesAnIdentityOrALocation() {
        val identityKeys = setOf("plmn_mcc", "plmn_mnc", "tac", "nci", "pci", "cell_id", "tmsi", "imsi")
        for (row in rows) {
            assertTrue(row.fields.keys.none { it.removePrefix("f.") in identityKeys }, "Identity field at ${row.stream} seq ${row.seq}")
        }
    }

    private companion object {
        val CAPTURES = setOf("cap2", "cap2g", "cap3", "cap4", "cap5")
        const val EVENT_COUNT = 123

        // The enrich rules whose result has no field of its own (the connection release detail in
        // the 5G NAS log, the user plane cipher, the null-integrity check line and the reject PLMN)
        // are checked by the bridge golden test. Every event they complete is in the list above.
        val PROVEN = listOf(
            ProvenRow("nr_page_dlm", "PagingObserved", mapOf("net_type" to "NET_TYPE_NR_SA")),
            ProvenRow("nr_page_ueid", "PagingObserved", mapOf("id_type" to "IDENTITY_TYPE_FIVE_G_S_TMSI")),
            ProvenRow("nr_rrc_smc", "SecurityModeObserved", mapOf("layer" to "LAYER_AS", "net_type" to "NET_TYPE_NR_SA")),
            ProvenRow("nr_conn_rel", "GenericEvent", mapOf("type" to "rrc.conn_release", "f.net_type" to "NET_TYPE_NR_SA")),
            ProvenRow("mm5g_auth_req", "GenericEvent", mapOf("type" to "nas.auth.request", "f.net_type" to "NET_TYPE_NR_SA")),
            ProvenRow(
                "mm5g_smc",
                "SecurityModeObserved",
                mapOf("layer" to "LAYER_NAS", "net_type" to "NET_TYPE_NR_SA", "imeisv_requested" to "true"),
            ),
            ProvenRow("mm5g_smc_int", "SecurityModeObserved", mapOf("layer" to "LAYER_NAS", "net_type" to "NET_TYPE_NR_SA", "accepted" to "true")),
            ProvenRow("mm5g_id_req", "IdentityRequested", mapOf("net_type" to "NET_TYPE_NR_SA", "identity_type" to "IDENTITY_TYPE_SUCI")),
            ProvenRow("mm5g_id_rsp", "IdentityRequested", mapOf("net_type" to "NET_TYPE_NR_SA", "responded" to "true")),
            ProvenRow("mm5g_reg_acc", "RegistrationState", mapOf("net_type" to "NET_TYPE_NR_SA")),
            ProvenRow("emm_id_req", "IdentityRequested", mapOf("net_type" to "NET_TYPE_LTE", "identity_type" to "IDENTITY_TYPE_IMSI")),
            ProvenRow("emm_smc", "SecurityModeObserved", mapOf("layer" to "LAYER_NAS", "net_type" to "NET_TYPE_LTE")),
            ProvenRow("emm_smc_int", "SecurityModeObserved", mapOf("layer" to "LAYER_NAS", "net_type" to "NET_TYPE_LTE", "accepted" to "true")),
            ProvenRow("lte_rrc_smc", "SecurityModeObserved", mapOf("layer" to "LAYER_AS", "net_type" to "NET_TYPE_LTE")),
            ProvenRow("lte_rrc_enc", "SecurityModeObserved", mapOf("layer" to "LAYER_AS", "enc_alg" to "CIPHER_ALG_EEA2")),
            ProvenRow("lte_rrc_int_chk", "SecurityModeObserved", mapOf("layer" to "LAYER_AS", "int_alg" to "INTEGRITY_ALG_EIA2")),
            ProvenRow("lte_conn_rel", "GenericEvent", mapOf("type" to "rrc.conn_release", "f.net_type" to "NET_TYPE_LTE")),
            ProvenRow("mm_auth_req", "GenericEvent", mapOf("type" to "nas.auth.request", "f.net_type" to "NET_TYPE_GSM")),
            ProvenRow("mm_auth_fail", "GenericEvent", mapOf("type" to "nas.auth.failure_sent", "f.net_type" to "NET_TYPE_GSM")),
            ProvenRow("mm_id_req", "IdentityRequested", mapOf("net_type" to "NET_TYPE_GSM", "layer" to "LAYER_GSM_MM")),
            ProvenRow("mm_id_rsp", "IdentityRequested", mapOf("net_type" to "NET_TYPE_GSM", "responded" to "true")),
            ProvenRow("rr_cipher_done", "SecurityModeObserved", mapOf("layer" to "LAYER_GSM_RR", "accepted" to "true")),
            ProvenRow("mm_cipher_ind", "SecurityModeObserved", mapOf("layer" to "LAYER_GSM_RR", "ciphering_on" to "true", "cs_domain" to "true")),
            ProvenRow("mm_lu_acc", "RegistrationState", mapOf("net_type" to "NET_TYPE_GSM")),
            ProvenRow("cm_reg_rej", "RejectReceived", mapOf("net_type" to "NET_TYPE_GSM", "cause" to "21")),
        )
    }
}
