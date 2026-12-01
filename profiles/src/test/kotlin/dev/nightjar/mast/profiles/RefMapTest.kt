package dev.nightjar.mast.profiles

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/**
 * Checks the reference F3 map (`f3maps/mpss-de-7.0.json`) against masked F3 records from five
 * captures of the reference phone (`refmap/reference-records.tsv`).
 *
 * Each record is what the bridge F3 decoder gives for one modem message: the source file name, the
 * template text from the message database and the raw arguments in frame order. The test applies
 * the map with the same rules as the mapper:
 * - Rules are tried in file order. The first rule whose `file` and `pattern` match the record and
 *   whose `when` condition holds takes the record. No other rule sees it.
 * - `file` and `pattern` must match the whole file name and the whole template text. A star
 *   matches any characters, also none.
 * - An emit rule makes one event. An enrich rule adds its fields to the newest event of rule `of`
 *   in the same capture when that event is at most `within_ms` older. Otherwise the line is dropped.
 * - A field `{"arg": name}` takes the argument at the position that `args` gives. With a value
 *   table, a raw value that is not in the table leaves the field out, so it stays unknown. A missing
 *   argument also leaves the field out. A condition on a missing argument is false.
 */
class RefMapTest {

    private val map: RefMap by lazy { RefMap.parse(mapFile().readText()) }
    private val records: List<Record> by lazy { readRecords() }
    private val result: MapResult by lazy { map.mapRecords(records) }

    // ---------------------------------------------------------------------------------------------
    // Map header and rule list

    @Test
    fun mapHeaderNamesTheReferenceModemBuildAndMainDatabase() {
        assertThat(map.schemaVersion).isEqualTo(1L)
        assertThat(map.id).isEqualTo("mpss-de-7.0")
        assertThat(map.version).isAtLeast(1L)
        assertThat(map.buildPrefix).isEqualTo("MPSS.DE.7.0")
        assertThat(map.qdbSha256).containsExactly(MAIN_QDB_SHA256)
    }

    @Test
    fun everyReferenceRowHasOneRuleWithItsStatus() {
        val ids = map.rules.map { it.id }
        assertWithMessage("Rule ids must be unique").that(ids).containsNoDuplicates()

        val proven = map.rules.filter { it.verified == PROVEN }.map { it.id }
        val pending = map.rules.filter { it.verified == PENDING }.map { it.id }
        assertThat(proven).containsExactlyElementsIn(PROVEN_RULES)
        // Rules that detectors request are added after the reference rows. They are pending too.
        assertThat(pending).containsAtLeastElementsIn(PENDING_RULES)
        assertThat(map.rules.filterNot { it.id in PROVEN_RULES }.map { it.verified }.toSet()).containsExactly(PENDING)
        assertThat(proven.size + pending.size).isEqualTo(map.rules.size)
    }

    @Test
    fun everyEnrichRuleNamesAnEarlierOrLaterEmitRule() {
        val emitIds = map.rules.filter { it.emitType != null }.map { it.id }.toSet()
        map.rules.filter { it.enrichOf != null }.forEach { rule ->
            assertWithMessage("Rule ${rule.id} enriches ${rule.enrichOf}").that(emitIds).contains(rule.enrichOf)
            assertWithMessage("Rule ${rule.id} within_ms").that(rule.withinMs).isAtLeast(1L)
            assertWithMessage("Rule ${rule.id} within_ms").that(rule.withinMs).isAtMost(MAX_WITHIN_MS)
        }
    }

    @Test
    fun securityAnomalyRulesComeAfterTheBenignLteSecurityCheckRules() {
        // Only the security anomaly rules can share a template with the check lines. The paging
        // and redirect anomaly rules read other templates, so their place in the list is free.
        val ids = map.rules.map { it.id }
        val lastCheck = maxOf(ids.indexOf("lte_rrc_int_chk"), ids.indexOf("lte_rrc_null_chk"))
        assertThat(lastCheck).isAtLeast(0)
        SECURITY_ANOMALY_RULES.forEach { id ->
            assertWithMessage(
                "Rule $id must come after the benign check rules",
            ).that(ids.indexOf(id)).isGreaterThan(lastCheck)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Capture records

    @Test
    fun fixtureHoldsRecordsFromAllFiveCaptures() {
        assertThat(records.map { it.capture }.toSet()).containsExactly("cap2", "cap2g", "cap3", "cap4", "cap5")
    }

    @Test
    fun everyCaptureRecordIsTakenByARule() {
        // The templates hold printf placeholders, so the text goes in as an argument, never as the
        // message template.
        assertWithMessage("%s", result.unmatched.joinToString("\n")).that(result.unmatched).isEmpty()
    }

    @Test
    fun everyProvenRuleTakesAtLeastOneCaptureRecord() {
        val silent = PROVEN_RULES.filter { (result.takenBy[it] ?: 0) == 0 }
        assertWithMessage("Proven rules that took no record: $silent").that(silent).isEmpty()
    }

    @Test
    fun anomalyRulesTakeNoRecordOfTheBenignCaptures() {
        val fired = ANOMALY_RULES.filter { (result.takenBy[it] ?: 0) > 0 }
        assertWithMessage("Anomaly rules that fired on benign captures: $fired").that(fired).isEmpty()
    }

    @Test
    fun benignCapturesNeverReportNullIntegrityOrNullCiphering() {
        result.events.forEach { event ->
            assertWithMessage("${event.ruleId} int_alg").that(event.fields["int_alg"]).isNotIn(NULL_INTEGRITY)
            assertWithMessage("${event.ruleId} enc_alg").that(event.fields["enc_alg"]).isNotIn(NULL_CIPHERS)
        }
    }

    @Test
    fun lteSecurityModeIsEnrichedFromTheCheckLinesWithTheStandardNumbers() {
        val lteCommands = result.events.filter { it.ruleId == "lte_rrc_smc" }
        assertThat(lteCommands).hasSize(2)
        lteCommands.forEach { event ->
            assertThat(event.type).isEqualTo("SecurityModeObserved")
            assertThat(event.fields["layer"]).isEqualTo("LAYER_AS")
            assertThat(event.fields["net_type"]).isEqualTo("NET_TYPE_LTE")
            assertThat(event.fields["int_alg"]).isEqualTo("INTEGRITY_ALG_EIA2")
            assertThat(event.fields["enc_alg"]).isEqualTo("CIPHER_ALG_EEA2")
        }
    }

    @Test
    fun benignCheckLinesWithAlgorithmZeroLeaveTheAlgorithmsUnknown() {
        // A check line never states EIA0 or EEA0. Those come only from the anomaly rules.
        val smc = template("lte_rrc_sec.c", "RRC SEC: Received RRC Security Mode Command DLM")
        val intCheck = template("lte_rrc_sec.c", "RRC SEC:EIA0 not valid*")
        val nullCheck = template("lte_rrc_sec.c", "RRC SEC:Null integrity is not valid*")
        val events = map.mapRecords(
            listOf(
                Record("synthetic", 0, "lte_rrc_sec.c", emptyList(), smc),
                Record("synthetic", 5, "lte_rrc_sec.c", listOf(192, 0, 3), intCheck),
                Record("synthetic", 10, "lte_rrc_sec.c", listOf(0, 0), nullCheck),
            ),
        ).events

        assertThat(events).hasSize(1)
        assertThat(events.single().fields).doesNotContainKey("int_alg")
        assertThat(events.single().fields).doesNotContainKey("enc_alg")
    }

    @Test
    fun lteCipherCodesMapToTheStandardAlgorithmsAndUnknownCodesStayUnknown() {
        result.events.filter { it.ruleId == "lte_rrc_enc" }.forEach { event ->
            assertThat(event.fields["enc_alg"]).isEqualTo("CIPHER_ALG_EEA2")
            assertThat(event.fields["accepted"]).isEqualTo(true)
        }
        val activation = template("lte_rrc_sec.c", "Initial Security Activation: copy comp K-RRC-enc*")

        fun cipherFor(code: Long): Any? = map.mapRecords(
            listOf(Record("synthetic", 0, "lte_rrc_sec.c", listOf(code), activation)),
        ).events.single().fields["enc_alg"]

        assertThat(cipherFor(2)).isEqualTo("CIPHER_ALG_EEA1")
        assertThat(cipherFor(3)).isEqualTo("CIPHER_ALG_EEA2")
        assertThat(cipherFor(7)).isNull()
        assertThat(cipherFor(-1)).isNull()
    }

    @Test
    fun nasSecurityModeCarriesTheIdentityRequestFlagAndTheIntegrityResult() {
        val nr = result.events.filter { it.ruleId == "mm5g_smc" }
        assertThat(nr).hasSize(4)
        nr.forEach { event ->
            assertThat(event.fields["net_type"]).isEqualTo("NET_TYPE_NR_SA")
            assertThat(event.fields["imeisv_requested"]).isAnyOf(true, false)
            assertThat(event.fields["accepted"]).isEqualTo(true)
        }
        val lte = result.events.single { it.ruleId == "emm_smc" }
        assertThat(lte.fields["accepted"]).isEqualTo(true)
        val done = result.events.single { it.ruleId == "emm_smc_done" }
        assertThat(done.fields).containsExactly("layer", "LAYER_NAS", "net_type", "NET_TYPE_LTE", "accepted", true)
    }

    @Test
    fun identityRequestsCarryTheRequestedTypeAndTheResponse() {
        val nr = result.events.single { it.ruleId == "mm5g_id_req" }
        assertThat(nr.fields["identity_type"]).isEqualTo("IDENTITY_TYPE_SUCI")
        assertThat(nr.fields["responded"]).isEqualTo(true)

        val lte = result.events.single { it.ruleId == "emm_id_req" }
        assertThat(lte.fields["identity_type"]).isEqualTo("IDENTITY_TYPE_IMSI")
        assertThat(lte.fields["layer"]).isEqualTo("LAYER_NAS")

        val gsm = result.events.filter { it.ruleId == "mm_id_req" }
        assertThat(gsm).hasSize(2)
        gsm.forEach { event ->
            // The 2G line does not print the type, so the type stays unknown.
            assertThat(event.fields).doesNotContainKey("identity_type")
            assertThat(event.fields["responded"]).isEqualTo(true)
        }
    }

    @Test
    fun authenticationLinesAreNasProcedureEventsWithTheNetworkTypeAndLayer() {
        val nr = result.events.filter { it.ruleId == "mm5g_auth_req" }
        assertThat(nr).hasSize(2)
        nr.forEach { event ->
            assertThat(event.type).isEqualTo("NasProcedureObserved")
            assertThat(event.fields).containsExactly(
                "procedure",
                "PROCEDURE_AUTH_REQUEST",
                "net_type",
                "NET_TYPE_NR_SA",
                "layer",
                "LAYER_NAS",
            )
        }
        val gsm = result.events.filter { it.ruleId == "mm_auth_req" }
        assertThat(gsm).hasSize(3)
        gsm.forEach { event ->
            assertThat(event.type).isEqualTo("NasProcedureObserved")
            assertThat(event.fields).containsExactly(
                "procedure",
                "PROCEDURE_AUTH_REQUEST",
                "net_type",
                "NET_TYPE_GSM",
                "layer",
                "LAYER_GSM_MM",
            )
        }
        // The 2G failure line prints no cause, so the cause stays unknown.
        val failure = result.events.single { it.ruleId == "mm_auth_fail" }
        assertThat(failure.type).isEqualTo("NasProcedureObserved")
        assertThat(failure.fields).containsExactly(
            "procedure",
            "PROCEDURE_AUTH_FAILURE",
            "net_type",
            "NET_TYPE_GSM",
            "layer",
            "LAYER_GSM_MM",
        )
    }

    @Test
    fun unknownIdentityTypeCodesStayUnknown() {
        val request = template("mm5g_security.c", "DS: SUB %d =MM5G= Received IDENTITY_REQUEST message*")
        val event = map.mapRecords(
            listOf(Record("synthetic", 0, "mm5g_security.c", listOf(0, 9, 0), request)),
        ).events.single()
        assertThat(event.type).isEqualTo("IdentityRequested")
        assertThat(event.fields).doesNotContainKey("identity_type")
    }

    @Test
    fun nrReleaseWithoutRedirectIsAGenericEvent() {
        val releases = result.events.filter { it.ruleId == "nr_conn_rel" }
        assertThat(releases).hasSize(12)
        releases.forEach { event ->
            assertThat(event.type).isEqualTo("GenericEvent")
            assertThat(event.fields["type"]).isEqualTo("rrc.conn_release")
            assertThat(event.fields["fields"]).isEqualTo(mapOf("net_type" to "NET_TYPE_NR_SA"))
        }
        assertThat(result.events.none { it.type == "RedirectObserved" }).isTrue()
    }

    @Test
    fun nrReleaseWithRedirectIsARedirectEnrichedByTheNasLine() {
        val rrc = template("nr5g_rrc_crp.c", "CRP: Sent NR5G_RRC_CONN_REL_IND to NAS*")
        val nas = template("mm5g_connection_handler.c", "DS: SUB %d =MM5G= NR5G_RRC_CONN_REL_IND*")
        val mapped = map.mapRecords(
            listOf(
                Record("synthetic", 0, "nr5g_rrc_crp.c", listOf(51, 3), rrc),
                Record("synthetic", 5, "mm5g_connection_handler.c", listOf(0, 2, 52, 3, 0), nas),
            ),
        )
        val event = mapped.events.single()
        assertThat(event.ruleId).isEqualTo("nr_conn_rel_redirect")
        assertThat(event.type).isEqualTo("RedirectObserved")
        assertThat(event.fields["source_net_type"]).isEqualTo("NET_TYPE_NR_SA")
        assertThat(event.fields["kind"]).isEqualTo("KIND_CONNECTION_RELEASE")
        assertThat(event.fields["release_reason"]).isEqualTo(52L)
        assertThat(event.fields).doesNotContainKey("target_net_type")
    }

    @Test
    fun nrReleaseWithoutTheRedirectArgumentIsTakenByNoRule() {
        val rrc = template("nr5g_rrc_crp.c", "CRP: Sent NR5G_RRC_CONN_REL_IND to NAS*")
        val mapped = map.mapRecords(listOf(Record("synthetic", 0, "nr5g_rrc_crp.c", listOf(51), rrc)))
        assertThat(mapped.events).isEmpty()
        assertThat(mapped.unmatched).hasSize(1)
    }

    @Test
    fun gsmCipheringIndicationStatesOnlyPositiveCiphering() {
        val indications = result.events.filter { it.ruleId == "mm_cipher_ind" }
        assertThat(indications).hasSize(7)
        indications.forEach { event ->
            assertThat(event.fields["cs_domain"]).isEqualTo(true)
            // Status 1 means ciphering on. Any other status leaves the field unknown.
            assertThat(event.fields["ciphering_on"]).isAnyOf(true, null)
        }
        assertThat(indications.count { it.fields["ciphering_on"] == true }).isGreaterThan(0)
        assertThat(indications.count { !it.fields.containsKey("ciphering_on") }).isGreaterThan(0)
    }

    @Test
    fun gsmRejectCarriesCauseAndNetworkType() {
        val reject = result.events.single { it.ruleId == "cm_reg_rej" }
        assertThat(reject.type).isEqualTo("RejectReceived")
        assertThat(reject.fields["net_type"]).isEqualTo("NET_TYPE_GSM")
        assertThat(reject.fields["cause"]).isEqualTo(21L)
        assertThat(reject.fields).doesNotContainKey("procedure")
    }

    @Test
    fun registrationAcceptsGiveTheNetworkTypeWithoutAHomeOrRoamingClaim() {
        val accepts = result.events.filter { it.ruleId == "mm5g_reg_acc" || it.ruleId == "mm_lu_acc" }
        assertThat(accepts).hasSize(12)
        accepts.forEach { event ->
            assertThat(event.type).isEqualTo("RegistrationState")
            assertThat(event.fields).doesNotContainKey("state")
            assertThat(event.fields).doesNotContainKey("roaming")
        }
    }

    @Test
    fun pagingRecordsGiveNrPagingWithTheNetworkTypeOnly() {
        val pages = result.events.filter { it.ruleId == "nr_page_dlm" }
        assertThat(pages).hasSize(42)
        pages.forEach { event ->
            assertThat(event.type).isEqualTo("PagingObserved")
            assertThat(event.fields).containsExactly("net_type", "NET_TYPE_NR_SA")
        }
    }

    @Test
    fun pagingIdentityRecordsAreTheirOwnPagingEvents() {
        // In the captures the identity line comes thousands of log lines after the paging line, so
        // it cannot enrich it. Each identity line is its own paging event with the identity type.
        val identities = result.events.filter { it.ruleId == "nr_page_ueid" }
        assertThat(identities).hasSize(11)
        identities.forEach { event ->
            assertThat(event.type).isEqualTo("PagingObserved")
            // The modem prints the identity line for a paging record that carries this phone's
            // identity, so the event states that the page matched this phone.
            assertThat(event.fields).containsExactly(
                "net_type",
                "NET_TYPE_NR_SA",
                "id_type",
                "IDENTITY_TYPE_FIVE_G_S_TMSI",
                "matched_self",
                true,
            )
        }
        assertThat(map.rules.single { it.id == "nr_page_ueid_imsi" }.fields["matched_self"]).isEqualTo(true)
    }

    @Test
    fun pagingIdentityLineNextToAPagingLineGivesTwoEventsAndNoIdentityValue() {
        val page = template("nr5g_rrc_paging.c", "Received NR5G_RRC_PAGING_DLM*")
        val identity = template("nr5g_rrc_paging.c", "RRC PAGING: UE ID (5G-S-TMSI)*")
        val mapped = map.mapRecords(
            listOf(
                Record("synthetic", 0, "nr5g_rrc_paging.c", listOf(1), page),
                Record("synthetic", 5, "nr5g_rrc_paging.c", listOf(7, 8, 9), identity),
            ),
        )
        assertThat(mapped.events.map { it.ruleId }).containsExactly("nr_page_dlm", "nr_page_ueid").inOrder()
        assertThat(mapped.events[0].fields).doesNotContainKey("id_type")
        // The identity arguments are not bound, so no event carries them.
        mapped.events.forEach { event -> assertThat(event.fields.values).containsNoneOf(7L, 8L, 9L) }
    }

    @Test
    fun enrichOutsideTheWindowIsDropped() {
        val smc = template("lte_rrc_sec.c", "RRC SEC: Received RRC Security Mode Command DLM")
        val nullCheck = template("lte_rrc_sec.c", "RRC SEC:Null integrity is not valid*")
        val mapped = map.mapRecords(
            listOf(
                Record("synthetic", 0, "lte_rrc_sec.c", emptyList(), smc),
                Record("synthetic", 201, "lte_rrc_sec.c", listOf(2, 2), nullCheck),
                // A line in another capture never enriches this one.
                Record("other", 5, "lte_rrc_sec.c", listOf(2, 2), nullCheck),
            ),
        )
        assertThat(mapped.events.single().fields).doesNotContainKey("int_alg")
        assertThat(mapped.droppedEnrich).isEqualTo(2)
    }

    @Test
    fun enrichBeforeItsTargetIsDropped() {
        val smc = template("lte_rrc_sec.c", "RRC SEC: Received RRC Security Mode Command DLM")
        val nullCheck = template("lte_rrc_sec.c", "RRC SEC:Null integrity is not valid*")
        val mapped = map.mapRecords(
            listOf(
                Record("synthetic", 0, "lte_rrc_sec.c", listOf(2, 2), nullCheck),
                Record("synthetic", 5, "lte_rrc_sec.c", emptyList(), smc),
            ),
        )
        assertThat(mapped.events.single().fields).doesNotContainKey("int_alg")
        assertThat(mapped.droppedEnrich).isEqualTo(1)
    }

    // ---------------------------------------------------------------------------------------------
    // Pending anomaly rules on their own templates (not yet proven on a capture)

    @Test
    fun pendingAnomalyRulesProduceTheirEventsOnTheirTemplates() {
        fun single(file: String, template: String, args: List<Long>): MappedEvent =
            map.mapRecords(listOf(Record("synthetic", 0, file, args, template))).events.single()

        val sc0 = single("rr_cipher.c", "gs%d:Cipher mode command with SC=0 (no ciphering)", listOf(1))
        assertThat(sc0.ruleId).isEqualTo("null_sc0")
        assertThat(sc0.fields["ciphering_on"]).isEqualTo(false)
        assertThat(sc0.fields["enc_alg"]).isEqualTo("CIPHER_ALG_A5_0")
        assertThat(sc0.fields["anomaly"]).isEqualTo("ANOMALY_SC_ZERO")

        val a52 = single("rr_cipher.c", "gs%d:WARNING: insecure A5_2 algorithm commanded(%1d)", listOf(1, 2))
        assertThat(a52.ruleId).isEqualTo("a5_2")
        assertThat(a52.fields["enc_alg"]).isEqualTo("CIPHER_ALG_A5_2")
        assertThat(a52.fields["anomaly"]).isEqualTo("ANOMALY_INSECURE_A5_2")

        val nullBoth = single(
            "nr5g_rrc_sec.c",
            "NULL integrity and ciphering configuration with nia0_allowed set to supported! ",
            emptyList(),
        )
        assertThat(nullBoth.ruleId).isEqualTo("null_int_ciph")
        assertThat(nullBoth.fields["enc_alg"]).isEqualTo("CIPHER_ALG_NEA0")
        assertThat(nullBoth.fields["int_alg"]).isEqualTo("INTEGRITY_ALG_NIA0")

        val eia0Template = "RRC SEC:EIA0 valid:LTE rel = %d  : Integrity algo = %d, Est cause = %d"
        val eia0 = single("lte_rrc_sec.c", eia0Template, listOf(192, 0, 3))
        assertThat(eia0.ruleId).isEqualTo("eia0_used")
        assertThat(eia0.fields["int_alg"]).isEqualTo("INTEGRITY_ALG_EIA0")
        // The same check line with a real algorithm is not an EIA0 event.
        val notEia0 = map.mapRecords(listOf(Record("synthetic", 0, "lte_rrc_sec.c", listOf(192, 2, 3), eia0Template)))
        assertThat(notEia0.events).isEmpty()

        // The real template names the network type with a short word that this project does not
        // use. The rule has a star in its place, so any text there matches.
        val unsecured = single(
            "lte_rrc_crp.c",
            "CRP: avoid I-network-type redir to G due to un-secured redirection not allowed.",
            emptyList(),
        )
        // The modem refused a redirect before security, so no redirect happened. It is a
        // GenericEvent and never a RedirectObserved, so no pre-security redirect reason sees it.
        assertThat(unsecured.ruleId).isEqualTo("lte_unsec_redir")
        assertThat(unsecured.type).isEqualTo("GenericEvent")
        assertThat(unsecured.fields["type"]).isEqualTo("rrc.unsecured_redirect_refused")
        assertThat(unsecured.fields).doesNotContainKey("pre_security")
    }

    @Test
    fun gsmLayerOneStartGivesTheCauseFromItsFlags() {
        val start = template("rr_l1_send.c", "gs%d:Starting L1 (gsm_only*")

        fun ruleFor(vararg args: Long): String =
            map.mapRecords(listOf(Record("synthetic", 0, "rr_l1_send.c", args.toList(), start))).events.single().ruleId

        assertThat(ruleFor(1, 1, 0, 0, 0, 0)).isEqualTo("gsm_l1_start")
        assertThat(ruleFor(1, 0, 1, 0, 0, 0)).isEqualTo("gsm_l1_reselect")
        assertThat(ruleFor(1, 0, 0, 0, 1, 0)).isEqualTo("gsm_l1_handover")
        assertThat(ruleFor(1, 0, 0, 0, 0, 1)).isEqualTo("gsm_l1_redirect")
        assertThat(ruleFor(1)).isEqualTo("gsm_l1_start")

        // Every start of 2G layer 1 is a change to GSM, so a redirect to 2G always gives one.
        listOf(
            listOf(1L, 1L, 0L, 0L, 0L, 0L) to null,
            listOf(1L, 0L, 1L, 0L, 0L, 0L) to "REASON_RESELECTION",
            listOf(1L, 0L, 0L, 0L, 1L, 0L) to "REASON_HANDOVER",
            listOf(1L, 0L, 0L, 0L, 0L, 1L) to "REASON_REDIRECT",
        ).forEach { (args, reason) ->
            val event = map.mapRecords(listOf(Record("synthetic", 0, "rr_l1_send.c", args, start))).events.single()
            assertWithMessage("args $args").that(event.type).isEqualTo("NetTypeChanged")
            assertWithMessage("args $args").that(event.fields["to_net_type"]).isEqualTo("NET_TYPE_GSM")
            assertWithMessage("args $args").that(event.fields["reason"]).isEqualTo(reason)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Privacy

    @Test
    fun identityAndLocationArgumentsAreNeverBound() {
        val byId = map.rules.associateBy { it.id }
        assertThat(byId.getValue("nr_page_ueid").args).isEmpty()
        // Position 3 of the reject line is the tracking area code.
        assertThat(byId.getValue("cm_reg_rej").args.values).doesNotContain(3)
    }

    @Test
    fun noRuleTakesTheRejectNetworkLine() {
        // The reject event has no network code field yet, so the map has no rule for this line.
        val rejectNetwork = "DS: SUB %d =REG= CM_REG_REJECT_IND PLMN=(%d - %d), Primary PLMN=(%d - %d)"
        val mapped = map.mapRecords(listOf(Record("synthetic", 0, "reg_send.c", listOf(0, 1, 1, 1, 1), rejectNetwork)))
        assertThat(mapped.events).isEmpty()
        assertThat(mapped.unmatched).hasSize(1)
        assertThat(records.none { it.template.contains("CM_REG_REJECT_IND PLMN") }).isTrue()
    }

    @Test
    fun fixtureIdentityAndLocationArgumentsAreMasked() {
        val identities = records.filter { it.template.startsWith("RRC PAGING: UE ID") }
        assertThat(identities).isNotEmpty()
        identities.forEach { assertThat(it.args).containsExactly(0L, 0L, 0L) }
        val rejects = records.filter { it.template.startsWith("REG_REJECT_IND: domain") }
        assertThat(rejects).isNotEmpty()
        rejects.forEach { assertThat(it.args[3]).isEqualTo(0L) }
    }

    // ---------------------------------------------------------------------------------------------
    // Test helpers

    @Test
    fun globMatchesWholeTextAndStarsMatchAnyCharacters() {
        assertThat(glob("a*c", "abc")).isTrue()
        assertThat(glob("a*c", "ac")).isTrue()
        assertThat(glob("a*c", "abcd")).isFalse()
        assertThat(glob("*", "")).isTrue()
        assertThat(glob("", "")).isTrue()
        assertThat(glob("", "a")).isFalse()
        assertThat(glob("a**b*c", "axxbyyc")).isTrue()
        assertThat(glob("x%d", "x%d")).isTrue()
        assertThat(glob("x%d", "x1")).isFalse()
    }

    @Test
    fun conditionParserAcceptsOnlyComparisonsWithDeclaredArguments() {
        val args = mapOf("a" to 0, "b" to 1)
        assertThat(Condition.parse("a == 1", args).holds(listOf(1, 0))).isTrue()
        assertThat(Condition.parse("a != -1 && b == 0", args).holds(listOf(5, 0))).isTrue()
        assertThat(Condition.parse("a != -1 && b == 0", args).holds(listOf(5, 1))).isFalse()
        assertThat(Condition.parse("b == 0", args).holds(listOf(5))).isFalse()
        listOf("a > 1", "c == 1", "a == x", "a ==", "", "a == 1 ||  b == 2").forEach { text ->
            assertWithMessage("Condition \"$text\"")
                .that(runCatching { Condition.parse(text, args) }.isFailure)
                .isTrue()
        }
    }

    @Test
    fun jsonReaderRefusesDuplicateKeysTrailingTextAndDeepNesting() {
        assertThat(JsonReader("""{"a": [1, -2.5e1, true, null, "x\"\nA"]}""").parseDocument())
            .isEqualTo(mapOf("a" to listOf(1L, -25.0, true, null, "x\"\nA")))
        listOf("""{"a": 1, "a": 2}""", """{"a": 1} x""", "[".repeat(MAX_JSON_DEPTH + 2), """{"a": 01}""", "")
            .forEach { text ->
                assertWithMessage("JSON \"$text\"")
                    .that(runCatching { JsonReader(text).parseDocument() }.isFailure)
                    .isTrue()
            }
    }

    /** The template of the first fixture record whose file is [file] and whose template matches [pattern]. */
    private fun template(file: String, pattern: String): String =
        records.firstOrNull { it.file == file && glob(pattern, it.template) }?.template
            ?: error("No fixture record for $file / $pattern")

    private fun mapFile(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (dir.resolve("settings.gradle.kts").isFile) return dir.resolve(MAP_PATH)
            dir = dir.parentFile
        }
        error("No settings.gradle.kts above ${File("").absolutePath}")
    }

    private fun readRecords(): List<Record> {
        val stream = javaClass.classLoader?.getResourceAsStream(FIXTURE)
            ?: error("Test resource $FIXTURE is missing")
        val lines = stream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
        return lines.withIndex()
            .filter { (_, line) -> line.isNotEmpty() && !line.startsWith("#") }
            .map { (index, line) ->
                val cols = line.split('\t')
                require(cols.size == FIXTURE_COLUMNS) {
                    "$FIXTURE line ${index + 1}: expected $FIXTURE_COLUMNS columns"
                }
                val args = if (cols[3].isEmpty()) {
                    emptyList()
                } else {
                    cols[3].split(',').map { arg ->
                        requireNotNull(arg.toLongOrNull()) { "$FIXTURE line ${index + 1}: bad argument \"$arg\"" }
                    }
                }
                val t = requireNotNull(cols[1].toLongOrNull()) { "$FIXTURE line ${index + 1}: bad time" }
                Record(cols[0], t, cols[2], args, cols[4])
            }
    }

    private companion object {
        const val MAP_PATH = "profiles/src/main/assets/f3maps/mpss-de-7.0.json"
        const val FIXTURE = "refmap/reference-records.tsv"
        const val FIXTURE_COLUMNS = 5
        const val MAIN_QDB_SHA256 = "5bedca35748ac8cc808aab2f1f7dff50d7aa05300eeca5fec75b17b93ed1473c"
        const val PROVEN = "proven"
        const val PENDING = "pending"
        const val MAX_WITHIN_MS = 60_000L

        val PROVEN_RULES = listOf(
            "nr_page_dlm", "nr_page_ueid", "nr_rrc_smc", "nr_conn_rel", "nr_conn_rel_mm",
            "mm5g_auth_req", "mm5g_smc", "mm5g_smc_int", "mm5g_id_req", "mm5g_id_rsp", "mm5g_reg_acc",
            "emm_id_req", "emm_smc", "emm_smc_int", "emm_smc_done",
            "lte_rrc_smc", "lte_rrc_enc", "lte_rrc_up_enc", "lte_rrc_int_chk", "lte_rrc_null_chk", "lte_conn_rel",
            "mm_auth_req", "mm_auth_fail", "mm_id_req", "mm_id_rsp", "rr_cipher_done", "mm_cipher_ind",
            "mm_lu_acc", "cm_reg_rej",
            // Requested rules that the reference captures proved later. Their records are in the fixture.
            "mm5g_auth_response", "emm_auth_response", "mm_auth_response", "lte_ueinfo_rach",
        )

        val SECURITY_ANOMALY_RULES = listOf("null_sc0", "a5_2", "null_int_ciph", "eia0_used")

        val ANOMALY_RULES =
            listOf("nr_page_ueid_imsi", "nr_conn_rel_redirect", "lte_unsec_redir") + SECURITY_ANOMALY_RULES

        val PENDING_RULES =
            ANOMALY_RULES + listOf("gsm_l1_redirect", "gsm_l1_reselect", "gsm_l1_handover", "gsm_l1_start")

        val NULL_INTEGRITY = setOf("INTEGRITY_ALG_EIA0", "INTEGRITY_ALG_NIA0")
        val NULL_CIPHERS = setOf("CIPHER_ALG_EEA0", "CIPHER_ALG_NEA0", "CIPHER_ALG_A5_0")
    }
}

// -------------------------------------------------------------------------------------------------
// Map model and mapper used by the test

private data class Record(
    val capture: String,
    val tMs: Long,
    val file: String,
    val args: List<Long>,
    val template: String,
)

private class MappedEvent(
    val ruleId: String,
    val type: String,
    val capture: String,
    val tMs: Long,
    val fields: MutableMap<String, Any?>,
)

private class MapResult(
    val events: List<MappedEvent>,
    val takenBy: Map<String, Int>,
    val unmatched: List<Record>,
    val droppedEnrich: Int,
)

private class Rule(
    val id: String,
    val file: String,
    val pattern: String,
    val args: Map<String, Int>,
    val values: Map<String, Map<String, Any?>>,
    val condition: Condition?,
    val emitType: String?,
    val enrichOf: String?,
    val withinMs: Long,
    val fields: Map<String, Any?>,
    val verified: String,
) {
    fun takes(record: Record): Boolean =
        glob(file, record.file) && glob(pattern, record.template) && (condition?.holds(record.args) ?: true)

    /** Field values for [record]. A field whose value is unknown is left out. */
    fun resolve(record: Record): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        fields.forEach { (name, spec) ->
            val argName = (spec as? Map<*, *>)?.get("arg") as? String
            if (argName == null) {
                out[name] = spec
                return@forEach
            }
            val position = args[argName] ?: return@forEach
            val raw = record.args.getOrNull(position) ?: return@forEach
            val table = values[argName]
            if (table == null) {
                out[name] = raw
            } else if (table.containsKey(raw.toString())) {
                out[name] = table[raw.toString()]
            }
        }
        return out
    }
}

private class RefMap(
    val schemaVersion: Long,
    val id: String,
    val version: Long,
    val buildPrefix: String,
    val qdbSha256: List<String>,
    val rules: List<Rule>,
) {
    fun mapRecords(records: List<Record>): MapResult {
        val events = ArrayList<MappedEvent>()
        val takenBy = HashMap<String, Int>()
        val unmatched = ArrayList<Record>()
        var dropped = 0
        val newest = HashMap<Pair<String, String>, MappedEvent>()
        records.forEach { record ->
            val rule = rules.firstOrNull { it.takes(record) }
            if (rule == null) {
                unmatched += record
                return@forEach
            }
            takenBy[rule.id] = (takenBy[rule.id] ?: 0) + 1
            val fields = rule.resolve(record)
            val emitType = rule.emitType
            if (emitType != null) {
                val event = MappedEvent(rule.id, emitType, record.capture, record.tMs, LinkedHashMap(fields))
                events += event
                newest[record.capture to rule.id] = event
            } else {
                val target = newest[record.capture to requireNotNull(rule.enrichOf)]
                val age = target?.let { record.tMs - it.tMs }
                if (target != null && age != null && age in 0..rule.withinMs) {
                    target.fields.putAll(fields)
                } else {
                    dropped++
                }
            }
        }
        return MapResult(events, takenBy, unmatched, dropped)
    }

    companion object {
        fun parse(text: String): RefMap {
            val root = JsonReader(text).parseDocument().obj("map")
            val match = root["qdb_match"].obj("qdb_match")
            val rules = root["rules"].list("rules").mapIndexed { i, value -> parseRule(value.obj("rules/$i"), i) }
            return RefMap(
                schemaVersion = root["schemaVersion"].long("schemaVersion"),
                id = root["map"].string("map"),
                version = root["version"].long("version"),
                buildPrefix = match["build_prefix"].string("build_prefix"),
                qdbSha256 = match["qdb_sha256"].list("qdb_sha256").map { it.string("qdb_sha256") },
                rules = rules,
            )
        }

        private fun parseRule(rule: Map<String, Any?>, index: Int): Rule {
            val at = "rules/$index"
            val unknown = rule.keys - RULE_KEYS
            require(unknown.isEmpty()) { "$at: unknown keys $unknown" }
            val args = (rule["args"]?.obj("$at/args") ?: emptyMap()).mapValues { (name, value) ->
                val position = value.long("$at/args/$name")
                require(position in 0..MAX_ARG_POSITION) { "$at/args/$name: position out of range" }
                position.toInt()
            }
            val values = (rule["values"]?.obj("$at/values") ?: emptyMap()).mapValues { (name, table) ->
                require(name in args) { "$at/values/$name: not an argument" }
                table.obj("$at/values/$name")
            }
            val emit = rule["emit"]?.obj("$at/emit")
            val enrich = rule["enrich"]?.obj("$at/enrich")
            require((emit == null) != (enrich == null)) { "$at: needs exactly one of emit and enrich" }
            val fields = (emit ?: enrich)?.get("fields").obj("$at/fields")
            fields.forEach { (name, spec) ->
                if (spec is Map<*, *> && spec.containsKey("arg")) {
                    val argName = spec["arg"] as? String
                    require(argName != null && argName in args) { "$at/fields/$name: argument is not declared" }
                }
            }
            return Rule(
                id = rule["id"].string("$at/id"),
                file = rule["file"].string("$at/file"),
                pattern = rule["pattern"].string("$at/pattern"),
                args = args,
                values = values,
                condition = rule["when"]?.string("$at/when")?.let { Condition.parse(it, args) },
                emitType = emit?.let { it["type"].string("$at/emit/type") },
                enrichOf = enrich?.let { it["of"].string("$at/enrich/of") },
                withinMs = enrich?.let { it["within_ms"].long("$at/enrich/within_ms") } ?: 0L,
                fields = fields,
                verified = rule["verified"].string("$at/verified"),
            )
        }

        private const val MAX_ARG_POSITION = 31L
        private val RULE_KEYS = setOf(
            "id", "file", "pattern", "args", "values", "when", "sim", "emit", "enrich", "verified", "provenance",
        )
    }
}

/** A `when` condition: comparisons `<arg> == <int>` or `<arg> != <int>`, joined by `&&`. */
private class Condition(private val terms: List<Term>) {
    class Term(val position: Int, val equal: Boolean, val value: Long)

    /** True when every comparison holds. A comparison on a missing argument is false. */
    fun holds(args: List<Long>): Boolean = terms.all { term ->
        val raw = args.getOrNull(term.position) ?: return@all false
        (raw == term.value) == term.equal
    }

    companion object {
        fun parse(text: String, args: Map<String, Int>): Condition {
            val terms = text.split("&&").map { part ->
                val tokens = part.trim().split(Regex("\\s+"))
                require(tokens.size == 3) { "Condition \"$text\": expected <arg> <op> <number>" }
                val (name, op, number) = tokens
                val position = requireNotNull(args[name]) { "Condition \"$text\": $name is not an argument" }
                require(op == "==" || op == "!=") { "Condition \"$text\": unknown operator $op" }
                val value = requireNotNull(number.toLongOrNull()) { "Condition \"$text\": $number is not a number" }
                Term(position, op == "==", value)
            }
            return Condition(terms)
        }
    }
}

/** Whole-text match where `*` matches any characters, also none. No other character is special. */
private fun glob(pattern: String, text: String): Boolean {
    var p = 0
    var t = 0
    var starP = -1
    var starT = 0
    while (t < text.length) {
        when {
            p < pattern.length && pattern[p] == '*' -> {
                starP = p++
                starT = t
            }

            p < pattern.length && pattern[p] == text[t] -> {
                p++
                t++
            }

            starP >= 0 -> {
                p = starP + 1
                t = ++starT
            }

            else -> return false
        }
    }
    while (p < pattern.length && pattern[p] == '*') p++
    return p == pattern.length
}

private fun Any?.obj(at: String): Map<String, Any?> {
    require(this is Map<*, *>) { "$at: expected an object" }
    return this.entries.associate { (key, value) -> key as String to value }
}

private fun Any?.list(at: String): List<Any?> {
    require(this is List<*>) { "$at: expected a list" }
    return this
}

private fun Any?.string(at: String): String {
    require(this is String) { "$at: expected a string" }
    return this
}

private fun Any?.long(at: String): Long {
    require(this is Long) { "$at: expected a whole number" }
    return this
}

private const val MAX_JSON_DEPTH = 32

/** A small strict JSON reader for the test: objects keep key order, duplicate keys are errors. */
private class JsonReader(private val text: String) {
    private var pos = 0

    fun parseDocument(): Any? {
        val value = value(0)
        skipSpace()
        require(pos == text.length) { "Text after the JSON value at $pos" }
        return value
    }

    private fun value(depth: Int): Any? {
        require(depth <= MAX_JSON_DEPTH) { "JSON nesting deeper than $MAX_JSON_DEPTH" }
        skipSpace()
        require(pos < text.length) { "Unexpected end of JSON" }
        val c = text[pos]
        return when {
            c == '{' -> objectValue(depth)
            c == '[' -> arrayValue(depth)
            c == '"' -> stringValue()
            text.startsWith("true", pos) -> literal("true", true)
            text.startsWith("false", pos) -> literal("false", false)
            text.startsWith("null", pos) -> literal("null", null)
            c == '-' || c in '0'..'9' -> numberValue()
            else -> throw IllegalArgumentException("Unexpected character '$c' at $pos")
        }
    }

    private fun literal(word: String, result: Any?): Any? {
        pos += word.length
        return result
    }

    private fun objectValue(depth: Int): Map<String, Any?> {
        pos++
        val out = LinkedHashMap<String, Any?>()
        skipSpace()
        if (peek() == '}') {
            pos++
            return out
        }
        while (true) {
            skipSpace()
            require(peek() == '"') { "Expected a key at $pos" }
            val key = stringValue()
            require(key !in out) { "Duplicate key \"$key\" at $pos" }
            skipSpace()
            require(next() == ':') { "Expected ':' at ${pos - 1}" }
            out[key] = value(depth + 1)
            skipSpace()
            when (next()) {
                ',' -> continue
                '}' -> return out
                else -> throw IllegalArgumentException("Expected ',' or '}' at ${pos - 1}")
            }
        }
    }

    private fun arrayValue(depth: Int): List<Any?> {
        pos++
        val out = ArrayList<Any?>()
        skipSpace()
        if (peek() == ']') {
            pos++
            return out
        }
        while (true) {
            out += value(depth + 1)
            skipSpace()
            when (next()) {
                ',' -> continue
                ']' -> return out
                else -> throw IllegalArgumentException("Expected ',' or ']' at ${pos - 1}")
            }
        }
    }

    private fun stringValue(): String {
        pos++
        val sb = StringBuilder()
        while (true) {
            val c = next()
            when {
                c == '"' -> return sb.toString()

                c == '\\' -> when (val e = next()) {
                    '"' -> sb.append('"')

                    '\\' -> sb.append('\\')

                    '/' -> sb.append('/')

                    'b' -> sb.append('\b')

                    'f' -> sb.append('\u000C')

                    'n' -> sb.append('\n')

                    'r' -> sb.append('\r')

                    't' -> sb.append('\t')

                    'u' -> {
                        require(pos + 4 <= text.length) { "Short \\u escape at $pos" }
                        val code =
                            requireNotNull(text.substring(pos, pos + 4).toIntOrNull(16)) { "Bad \\u escape at $pos" }
                        sb.append(code.toChar())
                        pos += 4
                    }

                    else -> throw IllegalArgumentException("Bad escape '\\$e' at ${pos - 1}")
                }

                c < ' ' -> throw IllegalArgumentException("Control character in a string at ${pos - 1}")

                else -> sb.append(c)
            }
        }
    }

    private fun numberValue(): Any {
        val start = pos
        if (peek() == '-') pos++
        require(pos < text.length && text[pos] in '0'..'9') { "Bad number at $start" }
        if (text[pos] == '0') {
            pos++
            require(pos >= text.length || text[pos] !in '0'..'9') { "Leading zero in number at $start" }
        } else {
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        var whole = true
        if (peek() == '.') {
            whole = false
            pos++
            require(pos < text.length && text[pos] in '0'..'9') { "Bad fraction at $start" }
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        if (peek() == 'e' || peek() == 'E') {
            whole = false
            pos++
            if (peek() == '+' || peek() == '-') pos++
            require(pos < text.length && text[pos] in '0'..'9') { "Bad exponent at $start" }
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        val token = text.substring(start, pos)
        return if (whole) {
            requireNotNull(token.toLongOrNull()) { "Number out of range at $start" }
        } else {
            token.toDouble()
        }
    }

    private fun skipSpace() {
        while (pos < text.length && text[pos] in " \t\r\n") pos++
    }

    private fun peek(): Char = if (pos < text.length) text[pos] else END

    private fun next(): Char {
        require(pos < text.length) { "Unexpected end of JSON" }
        return text[pos++]
    }

    private companion object {
        const val END = '\u0000'
    }
}
