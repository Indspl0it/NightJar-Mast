package dev.nightjar.mast.profiles

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/**
 * Checks the F3 map rules that the detector research notes request (`f3maps/mpss-de-7.0.json`,
 * the rules after the reference rows) against one masked record per rule
 * (`refmap-requested/requested-records.tsv`).
 *
 * The mapper rules are the same as in the reference map test:
 * - Rules are tried in file order. The first rule whose `file` and `pattern` match the record and
 *   whose `when` condition holds takes the record. No other rule sees it.
 * - `file` and `pattern` must match the whole file name and the whole template text. A star
 *   matches any characters, also none.
 * - An emit rule makes one event. An enrich rule adds its fields to the newest event of rule `of`
 *   when that event is at most `within_ms` older. Otherwise the line is dropped.
 * - A field `{"arg": name}` takes the argument at the position that `args` gives. With a value
 *   table, a raw value that is not in the table leaves the field out, so it stays unknown. A missing
 *   argument also leaves the field out. A condition on a missing argument is false.
 *
 * Every requested rule stays pending until the parser check of the detector that requested it
 * passes on a capture.
 *
 * A page that the modem matched to this phone carries `matched_self: true`. Paging-rate consumers
 * must skip those events: they count pages to this phone, not paging load on the cell.
 */
class RequestedRulesTest {

    private val map: RqMap by lazy { RqMap.parse(mapFile().readText()) }
    private val records: List<RqRecord> by lazy { readRecords(FIXTURE, withRule = true) }
    private val referenceRecords: List<RqRecord> by lazy { readRecords(REFERENCE_FIXTURE, withRule = false) }
    private val requested: Set<String> by lazy { REQUESTED_RULES.toSet() }

    // ---------------------------------------------------------------------------------------------
    // Rule list

    @Test
    fun requestedRuleIdsAreUnique() {
        assertThat(REQUESTED_RULES).containsNoDuplicates()
        assertThat(map.rules.map { it.id }).containsNoDuplicates()
    }

    @Test
    fun everyRequestedRuleIsInTheMapAndPendingUntilTheCapturesProveIt() {
        val byId = map.rules.associateBy { it.id }
        REQUESTED_RULES.forEach { id ->
            val rule = byId[id]
            assertWithMessage("Rule $id is missing").that(rule).isNotNull()
            val status = if (id in PROVEN_FROM_CAPTURES) PROVEN else PENDING
            assertWithMessage("Rule $id status").that(rule?.verified).isEqualTo(status)
        }
        // A proven rule states its capture evidence. Its fixture record comes from a capture.
        PROVEN_FROM_CAPTURES.forEach { id ->
            assertWithMessage("Rule $id provenance").that(byId[id]?.provenance).contains("cap")
            assertWithMessage("Rule $id fixture source").that(recordOf(id).source).isNotEqualTo("synthetic")
        }
    }

    @Test
    fun rulesWithNoCaptureRecordSayWhyTheyStayPending() {
        val byId = map.rules.associateBy { it.id }
        STILL_PENDING_AFTER_CAPTURE_CHECK.forEach { id ->
            assertWithMessage("Rule $id status").that(byId[id]?.verified).isEqualTo(PENDING)
            assertWithMessage("Rule $id provenance").that(byId[id]?.provenance).startsWith("Not proven:")
            assertWithMessage("Rule $id fixture source").that(recordOf(id).source).isEqualTo("synthetic")
        }
    }

    @Test
    fun requestedRulesComeAfterEveryReferenceRule() {
        val ids = map.rules.map { it.id }
        val firstRequested = ids.indexOfFirst { it in requested }
        assertThat(firstRequested).isAtLeast(0)
        assertWithMessage("Rules after the first requested rule that are not requested rules")
            .that(ids.drop(firstRequested).filterNot { it in requested })
            .isEmpty()
        assertThat(ids.drop(firstRequested)).containsExactlyElementsIn(REQUESTED_RULES).inOrder()
    }

    @Test
    fun everyEnrichRuleNamesAnEmitRule() {
        val emitIds = map.rules.filter { it.emitType != null }.map { it.id }.toSet()
        map.rules.filter { it.enrichOf != null }.forEach { rule ->
            assertWithMessage("Rule ${rule.id} enriches ${rule.enrichOf}").that(emitIds).contains(rule.enrichOf)
            assertWithMessage("Rule ${rule.id} within_ms").that(rule.withinMs).isAtLeast(1L)
            assertWithMessage("Rule ${rule.id} within_ms").that(rule.withinMs).isAtMost(MAX_WITHIN_MS)
        }
    }

    @Test
    fun nullAlgorithmRulesComeAfterTheBenignLteSecurityCheckRules() {
        val ids = map.rules.map { it.id }
        val lastCheck = maxOf(ids.indexOf("lte_rrc_int_chk"), ids.indexOf("lte_rrc_null_chk"))
        assertThat(lastCheck).isAtLeast(0)
        NULL_ALGORITHM_RULES.forEach { id ->
            assertWithMessage(
                "Rule $id must come after the benign check rules",
            ).that(ids.indexOf(id)).isGreaterThan(lastCheck)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture records

    @Test
    fun fixtureHasOneRecordForEveryRequestedRule() {
        val ruleColumn = records.map { it.rule }.filter { it in requested }
        assertThat(ruleColumn).containsExactlyElementsIn(REQUESTED_RULES)
        assertThat(records.map { it.rule }.filterNot { it in requested }).containsExactly(
            "lte_rrc_smc",
            "nr_rrc_smc",
            "emm_smc",
        )
    }

    @Test
    fun everyFixtureRecordIsTakenByItsRule() {
        records.forEach { record ->
            val taken = map.rules.firstOrNull { it.takes(record) }?.id
            // The templates hold printf placeholders, so the text goes in as an argument, never as
            // the message template.
            assertWithMessage("%s | %s", record.file, record.template).that(taken).isEqualTo(record.rule)
        }
    }

    @Test
    fun everyEnrichRecordFindsItsTarget() {
        val result = map.mapRecords(records)
        assertThat(result.unmatched).isEmpty()
        assertThat(result.droppedEnrich).isEqualTo(0)
    }

    @Test
    fun referenceRecordsAreStillTakenByTheReferenceRules() {
        val result = map.mapRecords(referenceRecords)
        assertWithMessage("%s", result.unmatched.joinToString("\n")).that(result.unmatched).isEmpty()
        // A requested rule that the captures proved takes its own capture records.
        val stolen = result.takenBy.keys.filter { it in requested && it !in PROVEN_FROM_CAPTURES }
        assertWithMessage("Requested rules that took a reference record: $stolen").that(stolen).isEmpty()
    }

    @Test
    fun benignCheckLinesNeverReachTheNullAlgorithmRules() {
        val checkRules = setOf("lte_rrc_int_chk", "lte_rrc_null_chk")
        val checks = referenceRecords.filter { record ->
            val taken = map.rules.firstOrNull { it.takes(record) }?.id
            taken != null && taken in checkRules
        }
        assertThat(checks).isNotEmpty()
        checks.forEach { check ->
            listOf(0L, 1L, 2L, 3L).forEach { code ->
                val record = check.copy(args = check.args.map { code })
                val taken = map.rules.firstOrNull { it.takes(record) }?.id
                assertWithMessage("%s with %s", check.template, code).that(taken).isIn(checkRules)
            }
        }
        val fired = map.mapRecords(referenceRecords).takenBy.keys.filter { it in NULL_ALGORITHM_RULES }
        assertThat(fired).isEmpty()
    }

    @Test
    fun fixtureArgumentsThatNoRuleReadsAreMasked() {
        val byId = map.rules.associateBy { it.id }
        records.forEach { record ->
            val bound = byId.getValue(record.rule).args.values.toSet()
            record.args.forEachIndexed { position, value ->
                if (position !in bound) {
                    assertWithMessage("${record.rule} argument $position").that(value).isEqualTo(0L)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Privacy

    @Test
    fun identityLocationAndKeyArgumentsAreNeverBound() {
        val byId = map.rules.associateBy { it.id }
        NO_ARGUMENT_RULES.forEach { id ->
            assertWithMessage("Rule $id binds arguments").that(byId.getValue(id).args).isEmpty()
        }
    }

    @Test
    fun excludedTemplatesAreTakenByNoRule() {
        EXCLUDED.forEach { (file, template, arity) ->
            val record = RqRecord("synthetic", 0, file, List(arity) { 1L }, template, "")
            assertWithMessage("%s", template).that(map.rules.firstOrNull { it.takes(record) }?.id).isNull()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Field values

    @Test
    fun matchedPagesAreMarkedSoPagingRateConsumersCanSkipThem() {
        assertThat(single("mm5g_page_ind").fields).containsEntry("matched_self", true)
        assertThat(single("mm5g_page_ind").fields).containsEntry("net_type", "NET_TYPE_NR_SA")
        assertThat(single("emm_page_ind").fields).containsEntry("matched_self", true)
        assertThat(single("emm_page_ind").fields).containsEntry("net_type", "NET_TYPE_LTE")
        // A page on the cell is not matched to this phone, so it counts toward the paging rate.
        assertThat(single("lte_paging_dlm").fields).doesNotContainKey("matched_self")
    }

    @Test
    fun ignoredPhoneSerialRequestIsAnImeiRequestWithNoSecurity() {
        // The line says "IMEI/IMEISV" and does not tell which. IMEI is the stand-in: both types give
        // the same reason in the phone serial check. The line states that no security context
        // exists, so the security state is NONE.
        val fields = single("emm_id_ignored_no_security").fields
        assertThat(fields).containsEntry("identity_type", "IDENTITY_TYPE_IMEI")
        assertThat(fields).containsEntry("security_state", "SECURITY_STATE_NONE")
        assertThat(fields).containsEntry("protected", false)
        assertThat(fields).containsEntry("responded", false)
    }

    @Test
    fun networkDetachesAreRejectEventsWithTheReattachFlagOnlyWhenTheLineStatesIt() {
        val noReattach = single("emm_detach_no_reattach")
        assertThat(noReattach.type).isEqualTo("RejectReceived")
        assertThat(noReattach.fields).containsEntry("procedure", "PROCEDURE_DETACH_NW")
        assertThat(noReattach.fields).containsEntry("reattach_required", false)
        assertThat(noReattach.fields).doesNotContainKey("cause")
        assertThat(single("emm_detach_reattach").fields).containsEntry("reattach_required", true)
        assertThat(single("emm_detach_imsi").fields).doesNotContainKey("reattach_required")
        val deregistration = single("mm5g_dereg_by_network")
        assertThat(deregistration.type).isEqualTo("RejectReceived")
        assertThat(deregistration.fields).containsEntry("procedure", "PROCEDURE_DEREGISTRATION_NW")
        assertThat(deregistration.fields).doesNotContainKey("reattach_required")
    }

    @Test
    fun ueInformationAndLoggedMeasurementRequestsAreSelectedByTheMessageId() {
        assertThat(ruleFor("lte_rrc_umid_ue_info", 67_962_381)).isEqualTo("lte_rrc_umid_ue_info")
        assertThat(ruleFor("lte_rrc_umid_ue_info", 67_962_382)).isEqualTo("lte_rrc_umid_logged_mdt")
        assertThat(ruleFor("lte_rrc_umid_ue_info", 5)).isNull()
        assertThat(ruleFor("nr_rrc_umid_ue_info", 0x1d0d060b, 0, 0)).isEqualTo("nr_rrc_umid_ue_info")
        assertThat(ruleFor("nr_rrc_umid_ue_info", 0x1d0d060c, 0, 0)).isEqualTo("nr_rrc_umid_logged_mdt")
        assertThat(ruleFor("nr_rrc_umid_ue_info", 5, 0, 0)).isEqualTo("nr_rrc_umid")
        assertThat(ruleFor("nr_rrc_umid_ue_info")).isEqualTo("nr_rrc_umid")
        assertThat(eventFor("lte_rrc_umid_ue_info", 67_962_381).fields)
            .containsEntry("kind", "KIND_UE_INFORMATION_REQUEST")
        assertThat(eventFor("nr_rrc_umid_ue_info", 0x1d0d060c, 0, 0).fields)
            .containsEntry("kind", "KIND_LOGGED_MDT_CONFIG")
    }

    @Test
    fun ueInformationReportLinesAreUeInformationRequestsWithTheLocationFlagOfTheReport() {
        // A radio link failure, logged measurement or connection failure report carries location.
        // A random access report does not.
        val reports = listOf(
            "lte_ueinfo_rlf" to true,
            "lte_ueinfo_logged_meas" to true,
            "lte_ueinfo_conn_failure" to true,
            "lte_ueinfo_rach" to false,
        )
        reports.forEach { (id, location) ->
            val event = single(id)
            assertWithMessage(id).that(event.type).isEqualTo("RrcEventObserved")
            assertWithMessage(id).that(event.fields).containsExactly(
                "kind",
                "KIND_UE_INFORMATION_REQUEST",
                "net_type",
                "NET_TYPE_LTE",
                "include_location_info",
                location,
            )
        }
        // The request mask line gives no report type, so it stays a generic event.
        assertThat(single("lte_ueinfo_mask").type).isEqualTo("GenericEvent")
    }

    @Test
    fun locationInformationFlagIsReadOnlyFromKnownValues() {
        assertThat(eventFor("nr_imdt_location_info", 1).fields).containsEntry("include_location_info", true)
        assertThat(eventFor("nr_imdt_location_info", 0).fields).containsEntry("include_location_info", false)
        assertThat(eventFor("nr_imdt_location_info", 5).fields).doesNotContainKey("include_location_info")
    }

    @Test
    fun gsmCipheringStartGivesTheAlgorithmAndUnknownCodesStayUnknown() {
        val a51 = eventFor("gsm_start_ciphering", 0, 1).fields
        assertThat(a51).containsEntry("enc_alg", "CIPHER_ALG_A5_1")
        assertThat(a51).containsEntry("ciphering_on", true)
        assertThat(eventFor("gsm_start_ciphering", 0, 3).fields).containsEntry("enc_alg", "CIPHER_ALG_A5_3")
        listOf(0L, 9L).forEach { code ->
            val fields = eventFor("gsm_start_ciphering", 0, code).fields
            assertWithMessage("code $code").that(fields).doesNotContainKey("enc_alg")
        }
    }

    @Test
    fun syncIndicationStatesOnlyPositiveCiphering() {
        assertThat(eventFor("mm_rr_sync_ciphering", 0, 0, 1).fields).containsEntry("ciphering_on", true)
        assertThat(eventFor("mm_rr_sync_ciphering", 0, 0, 0).fields).doesNotContainKey("ciphering_on")
        assertThat(eventFor("mm_rrc_sync_ciphering", 0, 0, 1, 0).fields).containsEntry("ciphering_on", true)
        assertThat(eventFor("mm_rrc_sync_ciphering", 0, 0, 7, 0).fields).doesNotContainKey("ciphering_on")
    }

    @Test
    fun lteRejectsCarryTheCauseAndTheProtectionFromTheSecurityHeader() {
        val plain = eventFor("emm_attach_reject", 0, 11, 0)
        assertThat(plain.type).isEqualTo("RejectReceived")
        assertThat(plain.fields).containsEntry("cause", 11L)
        assertThat(plain.fields).containsEntry("procedure", "PROCEDURE_ATTACH")
        assertThat(plain.fields).containsEntry("protected", false)
        assertThat(eventFor("emm_tau_reject", 0, 9, 2).fields).containsEntry("protected", true)
        assertThat(eventFor("emm_srv_reject", 0, 9, 12).fields).doesNotContainKey("protected")
        assertThat(eventFor("mm5g_reg_reject_unprotected", 0, 3).fields).containsEntry("protected", false)
    }

    @Test
    fun lteRedirectTargetsUseTheModemNumbersAndUnknownTargetsStayUnknown() {
        assertThat(eventFor("lte_redirect_target", 1).fields).containsEntry("target_net_type", "NET_TYPE_GSM")
        assertThat(eventFor("lte_redirect_target", 3).fields).containsEntry("target_net_type", "NET_TYPE_UMTS")
        assertThat(eventFor("lte_redirect_target", 6).fields).containsEntry("target_net_type", "NET_TYPE_NR_SA")
        // 4 and 5 are CDMA, which the contract has no network type for.
        assertThat(eventFor("lte_redirect_target", 4).fields).doesNotContainKey("target_net_type")
    }

    @Test
    fun securityModeLinesEnrichTheLteCommand() {
        val command = recordOf("lte_rrc_smc_complete").let { complete ->
            val target = records.first { it.rule == "lte_rrc_smc" }
            map.mapRecords(
                listOf(
                    target.copy(tMs = 0),
                    recordOf("lte_rrc_int_activation").copy(tMs = 5, args = listOf(2)),
                    complete.copy(tMs = 10),
                ),
            ).events.single()
        }
        assertThat(command.ruleId).isEqualTo("lte_rrc_smc")
        assertThat(command.fields).containsEntry("int_alg", "INTEGRITY_ALG_EIA2")
        assertThat(command.fields).containsEntry("accepted", true)

        val unknownCode = map.mapRecords(
            listOf(
                records.first { it.rule == "lte_rrc_smc" }.copy(tMs = 0),
                recordOf("lte_rrc_int_activation").copy(tMs = 5, args = listOf(1)),
            ),
        ).events.single()
        assertThat(unknownCode.fields).doesNotContainKey("int_alg")
    }

    @Test
    fun securityModeRejectsWithoutAuthenticationAreMarked() {
        listOf("mm5g_smc_reject_no_aka", "emm_smc_reject_no_context", "emm_smc_reject_no_partial").forEach { id ->
            val fields = single(id).fields
            assertWithMessage(id).that(fields).containsEntry("accepted", false)
            assertWithMessage(id).that(fields).containsEntry("aka_completed", false)
        }
        assertThat(single("emm_smc_accepted_without_aka").fields).containsEntry("accepted", true)
        assertThat(single("emm_smc_accepted_without_aka").fields).containsEntry("aka_completed", false)
    }

    @Test
    fun rrlpRequestIsALocationRequestAndEmergencyLinesAreOnlyGenericEvents() {
        val request = single("rrlp_measure_position_request")
        assertThat(request.type).isEqualTo("LocationRequest")
        assertThat(request.fields).containsExactly("protocol", "PROTOCOL_RRLP")
        listOf("lcs_emergency_call_start", "lcs_emergency_call_end", "lcs_emergency_state").forEach { id ->
            assertWithMessage(id).that(single(id).type).isEqualTo("GenericEvent")
        }
        val answered = map.mapRecords(
            listOf(
                recordOf("rrlp_measure_position_request").copy(tMs = 0),
                recordOf("rrlp_measurements_sent").copy(tMs = 20_000),
            ),
        ).events.single()
        assertThat(answered.fields).containsEntry("responded", true)
        val late = map.mapRecords(
            listOf(
                recordOf("rrlp_measure_position_request").copy(tMs = 0),
                recordOf("rrlp_measurements_sent").copy(tMs = 30_001),
            ),
        )
        assertThat(late.events.single().fields).doesNotContainKey("responded")
        assertThat(late.droppedEnrich).isEqualTo(1)
    }

    @Test
    fun genericEventsNameTheirKindAndCarryOnlyTheNetworkType() {
        map.rules.filter { it.id in requested && it.emitType == "GenericEvent" }.forEach { rule ->
            val type = rule.fields["type"]
            assertWithMessage("${rule.id} type").that(type is String && GENERIC_TYPE.matches(type)).isTrue()
            val inner = rule.fields["fields"] as? Map<*, *> ?: emptyMap<String, Any?>()
            assertWithMessage("${rule.id} fields").that(inner.keys - setOf("net_type")).isEmpty()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers

    /** The fixture record whose rule column is [id]. */
    private fun recordOf(id: String): RqRecord =
        records.firstOrNull { it.rule == id } ?: error("No fixture record for $id")

    /** The event that the fixture record of [id] gives on its own. */
    private fun single(id: String): RqEvent = map.mapRecords(listOf(recordOf(id))).events.single()

    /** The rule that takes the fixture record of [id] with the arguments [args]. */
    private fun ruleFor(id: String, vararg args: Long): String? {
        val record = recordOf(id).copy(args = args.toList())
        return map.rules.firstOrNull { it.takes(record) }?.id
    }

    /** The event from the fixture record of [id] with the arguments [args]. */
    private fun eventFor(id: String, vararg args: Long): RqEvent =
        map.mapRecords(listOf(recordOf(id).copy(args = args.toList()))).events.single()

    private fun mapFile(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (dir.resolve("settings.gradle.kts").isFile) return dir.resolve(MAP_PATH)
            dir = dir.parentFile
        }
        error("No settings.gradle.kts above ${File("").absolutePath}")
    }

    /**
     * Reads a fixture. The requested fixture has a sixth column with the rule that must take the
     * record. All records are read as one stream, so an enrich record finds its target record.
     */
    private fun readRecords(resource: String, withRule: Boolean): List<RqRecord> {
        val stream = javaClass.classLoader?.getResourceAsStream(resource)
            ?: error("Test resource $resource is missing")
        val lines = stream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
        val columns = if (withRule) 6 else 5
        return lines.withIndex()
            .filter { (_, line) -> line.isNotEmpty() && !line.startsWith("#") }
            .map { (index, line) ->
                val cols = line.split('\t')
                require(cols.size == columns) { "$resource line ${index + 1}: expected $columns columns" }
                val args = if (cols[3].isEmpty()) {
                    emptyList()
                } else {
                    cols[3].split(',').map { arg ->
                        requireNotNull(arg.toLongOrNull()) { "$resource line ${index + 1}: bad argument \"$arg\"" }
                    }
                }
                val t = requireNotNull(cols[1].toLongOrNull()) { "$resource line ${index + 1}: bad time" }
                val capture = if (withRule) REQUESTED_STREAM else cols[0]
                RqRecord(capture, t, cols[2], args, cols[4], if (withRule) cols[5] else "", source = cols[0])
            }
    }

    private companion object {
        const val MAP_PATH = "profiles/src/main/assets/f3maps/mpss-de-7.0.json"
        const val FIXTURE = "refmap-requested/requested-records.tsv"
        const val REFERENCE_FIXTURE = "refmap/reference-records.tsv"
        const val REQUESTED_STREAM = "requested"
        const val PENDING = "pending"
        const val PROVEN = "proven"
        const val MAX_WITHIN_MS = 60_000L

        /**
         * Requested rules that the reference captures prove: each fires in a capture with lines around
         * it that fix every field. Their capture records are in the reference fixture.
         */
        val PROVEN_FROM_CAPTURES = setOf(
            "mm5g_auth_response",
            "emm_auth_response",
            "mm_auth_response",
            "lte_ueinfo_rach",
        )

        /** Requested rules that were checked against the captures and never fire there. */
        val STILL_PENDING_AFTER_CAPTURE_CHECK = listOf(
            "mm5g_auth_response_eap",
            "mm5g_auth_failure_sent",
            "emm_auth_failure_sent",
            "gmm_auth_failure_sent",
            "lte_ueinfo_rlf",
            "lte_ueinfo_logged_meas",
            "lte_ueinfo_conn_failure",
        )
        val GENERIC_TYPE = Regex("[a-z0-9]+\\.[a-z0-9_]+")

        /** Every rule that a detector research note requests, in map order. */
        val REQUESTED_RULES = listOf(
            // Rows of the reference table that detectors requested
            "nitz_time_update", "mm_information", "emm_information", "mm5g_information",
            "nr_dl_ota_event", "nr_dl_ota_event_data", "nr_dl_ota_event_wait", "mmgsdi_refresh",
            // RRC connection, security mode and capability lines (early capability enquiry, exposure ratio)
            "lte_rrc_conn_request", "lte_rrc_conn_est_req", "lte_rrc_conn_setup", "lte_rrc_int_activation",
            "lte_rrc_smc_complete", "lte_rrc_smc_failure", "lte_rrc_cap_enquiry", "lte_rrc_cap_information",
            "lte_rrc_conn_release", "lte_rrc_conn_released", "nr_rrc_setup_request", "nr_rrc_setup",
            "nr_rrc_setup_fallback", "nr_rrc_smc_complete", "nr_rrc_cap_enquiry", "nr_rrc_cap_enquiry_eutra",
            "nr_rrc_cap_information_eutra", "nr_rrc_cap_container", "nr_rrc_release", "nr_rrc_released",
            "mm5g_conn_est_req", "mm5g_conn_est_cnf", "emm_conn_est_cnf", "mm_rr_est_req", "mm_rr_est_cnf",
            // NAS identity, attach, registration, authentication (identity request, phone serial notes)
            "mm5g_id_req_decoded", "mm5g_id_discard_no_suci", "mm5g_id_discard_emergency",
            "emm_id_ignored_no_security", "emm_id_discarded_not_imsi", "emm_id_req_header", "gmm_id_req",
            "gmm_id_rsp", "mm5g_reg_start", "emm_attach_request", "emm_attach_request_codecs", "gmm_attach_request",
            "mm_lu_request", "emm_attach_complete", "mm5g_auth_request", "emm_auth_request", "mm5g_auth_response",
            "mm5g_auth_response_eap", "emm_auth_response", "mm_auth_response", "mm5g_auth_failure_sent",
            "emm_auth_failure_sent", "gmm_auth_failure_sent", "emm_deregistered", "mm5g_deregistered",
            "emm_smc_imeisv", "emm_no_security_context", "emm_dl_security_header", "mm5g_dl_plain_message",
            "mm5g_security_context_present", "mm5g_no_security_context",
            // Rejects and network detach (reject notes)
            "mm5g_reg_reject", "mm5g_srv_reject", "mm5g_reg_reject_unprotected", "mm5g_srv_reject_unprotected",
            "mm5g_dereg_by_network", "emm_attach_reject", "emm_tau_reject", "emm_srv_reject",
            "emm_detach_no_reattach", "emm_detach_reattach", "emm_detach_imsi", "mm_attach_rejected_event",
            "mm_tau_rejected_event", "mm_auth_reject", "mm_lu_reject", "gmm_attach_reject", "gmm_rau_reject",
            "reg_reject_ind", "mm5g_ota_dl_reg_accept", "mm5g_ota_dl_config_update", "mm5g_ota_dl",
            "mm5g_ota_dl_cause", "mm5g_ota_dl_dereg", "mm5g_ota_dl_type", "mm5g_ota_ul_config_complete",
            "mm5g_ota_ul_service_request", "emm_ota_dl", "emm_ota_dl_cause", "emm_ota_dl_type",
            // Authentication failure and reject loop
            "usim_authenticate", "usim_auth_response", "mm_perform_auth", "gmm_auth_cipher_reject", "mm_mmgsdi_cnf",
            "mm5g_auth_usim_status", "mm5g_auth_max_failures", "mm5g_auth_reject", "mm5g_auth_reject_snpn",
            "mm5g_auth_reject_ftai", "reg_reg_reject_received", "mm_reg_reject_sent", "gmm_auth_rejected_cleanup",
            "mm_auth_debug_start", "mm_auth_debug_usim", "mm_auts_length", "emm_auts_length", "emm_auth_reject",
            "emm_auth_reject_ftai", "emm_auth_reject_decoded", "mm5g_reg_reject_sent",
            "mm5g_auth_reject_plain_discarded", "mm5g_auts_length", "mm5g_auth_reject_decoded",
            "mm_auth_reject_invalid", "mm_network_auth_failed", "gmm_network_auth_failed", "emm_network_auth_failed",
            "emm_auth_request_decoded", "mm5g_auth_failure_reported", "mm5g_auth_reject_decode",
            // Measurement, logged measurement and UE information requests (location measurement note)
            "nr_imdt_location_info", "nr_imdt_fix_started", "lte_location_info_r10", "nr_logged_meas_cfg",
            "lte_mdt_t330_stop", "lte_mdt_validity_stop", "lte_rrc_umid_ue_info", "lte_rrc_umid_logged_mdt",
            "nr_rrc_umid_ue_info", "nr_rrc_umid_logged_mdt", "nr_rrc_umid", "lte_ueinfo_rlf",
            "lte_ueinfo_logged_meas", "lte_ueinfo_conn_failure", "lte_ueinfo_rach", "lte_ueinfo_mask",
            "nr_ueinfo_fix_started",
            // Null and weak algorithm lines (null cipher, weaker 2G cipher notes)
            "lte_null_integrity_valid", "lte_eia0_configured", "lte_null_integrity_invalid_config", "lte_cipher_none",
            "lte_reest_null_integrity", "lte_ho_null_integrity", "nas_cipher_per_message",
            "nas_integrity_per_message", "emm_emc_null_allowed", "emm_emc_null_not_allowed",
            "mm5g_mm_emc_null_allowed", "mm5g_mm_emc_null_not_allowed", "mm5g_emc_null_allowed",
            "mm5g_emc_null_not_allowed", "mm5g_dummy_null_integrity", "nr_null_cipher_algorithm",
            "nr_null_integrity_algorithm", "nr_null_integrity_pdu", "nr_null_algorithm_config", "nr_sn_nea0_lte_ho",
            "nr_sn_nea0_nr_keys", "nr_sn_nea0_sn_keys", "lte_sn_up_enc_algo", "nr_sn_cipher_algo",
            "nr_sn_integrity_algo", "gsm_start_ciphering", "gsm_cipher_unsupported", "gsm_cipher_logging_gated",
            "gsm_l1_ciphering_enabled", "gsm_l1_ciphering_disabled", "gsm_rr_sync_ind", "mm_rr_sync_ciphering",
            "mm_rrc_sync_ciphering", "gprs_llc_gea", "gprs_llc_gea_info", "gmm_attach_accept_unciphered",
            // Redirect before security (pre-security redirect note)
            "lte_redirect_target", "lte_redirect_type", "lte_redirect_geran", "lte_redirect_utra",
            "lte_redirect_present", "lte_unsecured_redirect_flag", "nr_release_redirect_ie",
            "emm_unsecured_redirect_policy",
            // 2G control-plane location (RRLP outside emergency note)
            "rrlp_message", "rrlp_measure_position_request", "rrlp_method_ms_assisted", "rrlp_method_ms_based",
            "lcs_session_ms_assisted", "lcs_session_ms_based", "rrlp_eotd_unsupported", "rrlp_session_type",
            "lcs_network_induced_request", "lcs_user_initiated_request", "lcs_mt_lr_notification",
            "lcs_emergency_call_start", "lcs_emergency_call_end", "lcs_emergency_state", "rrlp_measurements_sent",
            "rrlp_cached_position_sent", "rrlp_protocol_error",
            // System information and barring (system information flip-flop note)
            "lte_si_value_tag_changed", "lte_si_value_tag_change_detected", "lte_si_value_tag_match",
            "lte_si_modification_paging", "lte_si_modification_ignored", "lte_etws_paging", "lte_paging_dlm",
            "nr_short_message", "nr_short_message_ignored", "lte_cell_barred_flags", "lte_frequency_barred",
            "lte_serving_cell_barred", "nr_cell_barred_mib", "nr_cell_bar_request", "nr_cell_bar_list",
            "nr_sib_updated", "lte_sib_updated",
            // Security mode without authentication (SMC without AKA note)
            "emm_smc_ksi", "mm5g_partial_native_context", "mm5g_full_native_context_reuse", "mm5g_no_native_context",
            "mm5g_smc_reject_no_aka", "emm_partial_native_context", "emm_full_native_context_reuse",
            "emm_smc_reject_no_context", "emm_smc_reject_no_partial", "emm_smc_accepted_without_aka",
            "emm_attach_invalidates_context", "mm5g_sec_check_info", "mm5g_sec_prot_info", "mm5g_current_context",
            // Temporary identity updates and matched pages (stale temporary identity note). A matched page
            // carries matched_self: paging-rate consumers skip it.
            "nr_identity_update", "nr_identity_update_unchanged", "mm5g_identity_push", "mm5g_config_update_complete",
            "mm5g_page_ind", "nr_page_ind_to_nas", "lte_identity_update", "emm_page_ind",
        )

        /** Rules that report a null or weak algorithm. They must never take a benign check line. */
        val NULL_ALGORITHM_RULES = listOf(
            "lte_null_integrity_valid", "lte_eia0_configured", "lte_null_integrity_invalid_config", "lte_cipher_none",
            "lte_reest_null_integrity", "lte_ho_null_integrity",
            "nr_null_cipher_algorithm", "nr_null_integrity_algorithm", "nr_null_integrity_pdu",
            "nr_null_algorithm_config",
            "nr_sn_nea0_lte_ho", "nr_sn_nea0_nr_keys", "nr_sn_nea0_sn_keys",
        )

        /** Rules on lines that print identities, cell or frequency numbers. They bind no argument. */
        val NO_ARGUMENT_RULES = listOf(
            "lte_identity_update", "nr_identity_update", "nr_identity_update_unchanged", "mm5g_page_ind",
            "emm_page_ind",
            "nr_page_ind_to_nas", "nr_short_message", "nr_short_message_ignored", "lte_sib_updated", "nr_sib_updated",
            "nr_cell_barred_mib", "nr_cell_bar_request", "nr_cell_bar_list", "lte_cell_barred_flags",
            "rrlp_measure_position_request", "lcs_mt_lr_notification", "lcs_network_induced_request",
        )

        /** Templates with no rule: file, template and the number of arguments. */
        val EXCLUDED = listOf(
            // Prints ciphering key material.
            Triple("l1_null_if.c", "gs%d:Cipher Flag:%u Key:%#x %#x", 4),
            // The status of every card command, not only of authentication.
            Triple("uim.c", "UIM_%d: cmd status 0x%X SW1 0x%x,SW2 0x%x, Response data length 0x%x ", 5),
            // The reject event has no network code field yet.
            Triple("reg_send.c", "DS: SUB %d =REG= CM_REG_REJECT_IND PLMN=(%d - %d), Primary PLMN=(%d - %d)", 5),
        )
    }
}

// -------------------------------------------------------------------------------------------------
// Map model and mapper used by the test. Each test keeps its own copy, as the reference map test does.

private data class RqRecord(
    val capture: String,
    val tMs: Long,
    val file: String,
    val args: List<Long>,
    val template: String,
    val rule: String,
    /** The source column of the fixture: the capture that held the line, or `synthetic`. */
    val source: String = capture,
)

private class RqEvent(
    val ruleId: String,
    val type: String,
    val capture: String,
    val tMs: Long,
    val fields: MutableMap<String, Any?>,
)

private class RqResult(
    val events: List<RqEvent>,
    val takenBy: Map<String, Int>,
    val unmatched: List<RqRecord>,
    val droppedEnrich: Int,
)

private class RqRule(
    val id: String,
    val file: String,
    val pattern: String,
    val args: Map<String, Int>,
    val values: Map<String, Map<String, Any?>>,
    val condition: RqCondition?,
    val emitType: String?,
    val enrichOf: String?,
    val withinMs: Long,
    val fields: Map<String, Any?>,
    val verified: String,
    val provenance: String?,
) {
    fun takes(record: RqRecord): Boolean =
        rqGlob(file, record.file) && rqGlob(pattern, record.template) && (condition?.holds(record.args) ?: true)

    /** Field values for [record]. A field whose value is unknown is left out. */
    fun resolve(record: RqRecord): Map<String, Any?> {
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

private class RqMap(val rules: List<RqRule>) {
    fun mapRecords(records: List<RqRecord>): RqResult {
        val events = ArrayList<RqEvent>()
        val takenBy = HashMap<String, Int>()
        val unmatched = ArrayList<RqRecord>()
        var dropped = 0
        val newest = HashMap<Pair<String, String>, RqEvent>()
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
                val event = RqEvent(rule.id, emitType, record.capture, record.tMs, LinkedHashMap(fields))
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
        return RqResult(events, takenBy, unmatched, dropped)
    }

    companion object {
        fun parse(text: String): RqMap {
            val root = RqJsonReader(text).parseDocument().rqObj("map")
            val rules = root["rules"].rqList("rules").mapIndexed { i, value -> parseRule(value.rqObj("rules/$i"), i) }
            return RqMap(rules)
        }

        private fun parseRule(rule: Map<String, Any?>, index: Int): RqRule {
            val at = "rules/$index"
            val unknown = rule.keys - RULE_KEYS
            require(unknown.isEmpty()) { "$at: unknown keys $unknown" }
            val args = (rule["args"]?.rqObj("$at/args") ?: emptyMap()).mapValues { (name, value) ->
                val position = value.rqLong("$at/args/$name")
                require(position in 0..MAX_ARG_POSITION) { "$at/args/$name: position out of range" }
                position.toInt()
            }
            val values = (rule["values"]?.rqObj("$at/values") ?: emptyMap()).mapValues { (name, table) ->
                require(name in args) { "$at/values/$name: not an argument" }
                table.rqObj("$at/values/$name")
            }
            val emit = rule["emit"]?.rqObj("$at/emit")
            val enrich = rule["enrich"]?.rqObj("$at/enrich")
            require((emit == null) != (enrich == null)) { "$at: needs exactly one of emit and enrich" }
            val fields = (emit ?: enrich)?.get("fields").rqObj("$at/fields")
            fields.forEach { (name, spec) ->
                if (spec is Map<*, *> && spec.containsKey("arg")) {
                    val argName = spec["arg"] as? String
                    require(argName != null && argName in args) { "$at/fields/$name: argument is not declared" }
                }
            }
            return RqRule(
                id = rule["id"].rqString("$at/id"),
                file = rule["file"].rqString("$at/file"),
                pattern = rule["pattern"].rqString("$at/pattern"),
                args = args,
                values = values,
                condition = rule["when"]?.rqString("$at/when")?.let { RqCondition.parse(it, args) },
                emitType = emit?.let { it["type"].rqString("$at/emit/type") },
                enrichOf = enrich?.let { it["of"].rqString("$at/enrich/of") },
                withinMs = enrich?.let { it["within_ms"].rqLong("$at/enrich/within_ms") } ?: 0L,
                fields = fields,
                verified = rule["verified"].rqString("$at/verified"),
                provenance = rule["provenance"]?.rqString("$at/provenance"),
            )
        }

        private const val MAX_ARG_POSITION = 31L
        private val RULE_KEYS = setOf(
            "id", "file", "pattern", "args", "values", "when", "sim", "emit", "enrich", "verified", "provenance",
        )
    }
}

/** A `when` condition: comparisons `<arg> == <int>` or `<arg> != <int>`, joined by `&&`. */
private class RqCondition(private val terms: List<Term>) {
    class Term(val position: Int, val equal: Boolean, val value: Long)

    /** True when every comparison holds. A comparison on a missing argument is false. */
    fun holds(args: List<Long>): Boolean = terms.all { term ->
        val raw = args.getOrNull(term.position) ?: return@all false
        (raw == term.value) == term.equal
    }

    companion object {
        fun parse(text: String, args: Map<String, Int>): RqCondition {
            val terms = text.split("&&").map { part ->
                val tokens = part.trim().split(Regex("\\s+"))
                require(tokens.size == 3) { "Condition \"$text\": expected <arg> <op> <number>" }
                val (name, op, number) = tokens
                val position = requireNotNull(args[name]) { "Condition \"$text\": $name is not an argument" }
                require(op == "==" || op == "!=") { "Condition \"$text\": unknown operator $op" }
                val value = requireNotNull(number.toLongOrNull()) { "Condition \"$text\": $number is not a number" }
                Term(position, op == "==", value)
            }
            return RqCondition(terms)
        }
    }
}

/** Whole-text match where `*` matches any characters, also none. No other character is special. */
private fun rqGlob(pattern: String, text: String): Boolean {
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

private fun Any?.rqObj(at: String): Map<String, Any?> {
    require(this is Map<*, *>) { "$at: expected an object" }
    return this.entries.associate { (key, value) -> key as String to value }
}

private fun Any?.rqList(at: String): List<Any?> {
    require(this is List<*>) { "$at: expected a list" }
    return this
}

private fun Any?.rqString(at: String): String {
    require(this is String) { "$at: expected a string" }
    return this
}

private fun Any?.rqLong(at: String): Long {
    require(this is Long) { "$at: expected a whole number" }
    return this
}

private const val RQ_MAX_JSON_DEPTH = 32

/** A small strict JSON reader for the test: objects keep key order, duplicate keys are errors. */
private class RqJsonReader(private val text: String) {
    private var pos = 0

    fun parseDocument(): Any? {
        val value = value(0)
        skipSpace()
        require(pos == text.length) { "Text after the JSON value at $pos" }
        return value
    }

    private fun value(depth: Int): Any? {
        require(depth <= RQ_MAX_JSON_DEPTH) { "JSON nesting deeper than $RQ_MAX_JSON_DEPTH" }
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
