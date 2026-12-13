package dev.nightjar.mast.dal.registry.profile

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.registry.lint.JsonArray
import org.junit.Test

/** The parser builds the typed model and refuses, with a JSON pointer, what the schema refuses. */
class DeviceProfileParserTest {

    private val file = "devices/test-phone.json"

    private fun parse(text: String): ProfileParseResult =
        DeviceProfileParser.parse(file, text.toByteArray(Charsets.UTF_8))

    /** The fixture profile with [old] replaced by [new]. In both, `'` stands for `"`. */
    private fun edited(old: String, new: String): String {
        val base = ProfileFixtures.profileJson()
        val from = old.replace('\'', '"')
        check(base.contains(from)) { "The fixture has no $from" }
        return base.replace(from, new.replace('\'', '"'))
    }

    private fun parsed(text: String): DeviceProfile {
        val result = parse(text)
        check(result is ProfileParseResult.Parsed) { "Expected a valid profile, got $result" }
        return result.profile
    }

    private fun problems(text: String): List<ProfileProblem> {
        val result = parse(text)
        check(result is ProfileParseResult.Invalid) { "Expected an invalid profile, got $result" }
        assertThat(result.problems).isNotEmpty()
        result.problems.forEach { assertThat(it.file).isEqualTo(file) }
        return result.problems
    }

    private fun pointers(text: String): List<String> = problems(text).map { it.pointer }

    @Test
    fun aModemClientCanPinItsUidAndNameTheBuildsItWasSeenOn() {
        val text = edited(
            "'transports': { 'diag': 'qrtr' }",
            "'transports': { 'diag': 'qrtr', 'known_modem_clients': [" +
                "{ 'name': 'cnd', 'process': '/vendor/bin/cnd', 'uid': 1000, 'verified_on': ['1.0.1'] }," +
                "{ 'name': 'plain', 'process': '/vendor/bin/plain' }] }",
        )
        assertThat(parsed(text).transports.knownModemClients).containsExactly(
            KnownModemClient("cnd", "/vendor/bin/cnd", 1000L, listOf("1.0.1")),
            KnownModemClient("plain", "/vendor/bin/plain"),
        ).inOrder()

        val badUid = text.replace("\"uid\": 1000", "\"uid\": -1")
        assertThat(pointers(badUid)).contains("/transports/known_modem_clients/0/uid")
    }

    @Test
    fun theSchemaExampleParsesIntoTheTypedModel() {
        val example = (ProfileFixtures.schema().members.getValue("examples") as JsonArray).items.first()
        val result = DeviceProfileParser.parse("devices/example-phone.json", example)
        check(result is ProfileParseResult.Parsed) { "The schema example must parse: $result" }
        val p = result.profile
        assertThat(p.profile).isEqualTo("example-phone")
        assertThat(p.match.models).containsExactly("EX-1000")
        assertThat(p.transports.diagCmd).isEqualTo(DiagCmdEndpoint(4097, 1, 0, 35))
        assertThat(p.transports.dci).isEqualTo(DciEndpoint(3, 38))
        assertThat(p.transports.logOrder).containsExactly("diag", "dci").inOrder()
        assertThat(p.transports.knownModemClients)
            .containsExactly(KnownModemClient("example_client", "example.process"))
        assertThat(p.qrtrServices).containsExactly("dms", 2L, "nas", 3L, "uim", 11L)
        assertThat(p.qdb.source).isEqualTo(QdbSource.MODEM_PARTITION)
        assertThat(p.qdb.qdbs.map { it.role }).containsExactly(QdbRole.MAIN, QdbRole.MODEM_OEM).inOrder()
        assertThat(p.qdb.qdbs[0].buildId).isEqualTo("EXAMPLE.MODEM.1.0-00001")
        assertThat(p.qdb.qdbs[1].buildId).isNull()
        assertThat(p.maskSets.standard.base).isEqualTo("vendor_diag_cfg")
        assertThat(p.maskSets.standard.ssids).containsExactly(SsidEntry(3000, null), SsidEntry(4000, 255L)).inOrder()
        assertThat(p.maskSets.standard.logCodes).containsExactly(LogCodeRange(45056, 45311))
        assertThat(p.maskSets.research.ssidRanges).containsExactly(SsidRange(3000, 3013, null))
        val nv = p.nvAllowList.single()
        assertThat(nv.writable).isTrue()
        assertThat(nv.applies).isEqualTo(NvApplies.ON_MODEM_RESTART)
        assertThat(nv.revert).isEqualTo(NvRevert.RESTORE_PREV)
        assertThat(p.gpsConf).containsExactly(GpsConfFile("/vendor/etc/gps.conf", verified = false))
        val keylogTypes = OemValue.Ids(mapOf("example_event" to 1L))
        assertThat(p.oem).containsExactly("example_oem", mapOf("keylog_types" to keylogTypes))
    }

    @Test
    fun theFixtureProfileParses() {
        val p = parsed(ProfileFixtures.profileJson())
        assertThat(p.schemaVersion).isEqualTo(1)
        assertThat(p.oemExtension).isNull()
        assertThat(p.tierHint).isNull()
        assertThat(p.transports.diagCmd).isNull()
        assertThat(p.transports.logOrder).isEmpty()
    }

    @Test
    fun malformedJsonIsRefusedWithoutACrash() {
        listOf("", "{", "not json", "[]", "null", "{\"profile\": }", "\u0000").forEach { text ->
            val result = parse(text)
            assertThat(result).isInstanceOf(ProfileParseResult.Invalid::class.java)
        }
        val random = java.util.Random(7)
        repeat(200) {
            val bytes = ProfileFixtures.profileBytes().copyOf()
            repeat(5) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
            DeviceProfileParser.parse(file, bytes) // must return, never throw
        }
    }

    @Test
    fun aFileOverTheSizeLimitIsRefused() {
        val big = ByteArray(DeviceProfileParser.MAX_PROFILE_BYTES + 1) { ' '.code.toByte() }
        assertThat(DeviceProfileParser.parse(file, big)).isInstanceOf(ProfileParseResult.Invalid::class.java)
    }

    @Test
    fun missingRequiredKeysAreNamedAtTheirParent() {
        val text = ProfileFixtures.profileJson().replace("\"chipset\": \"qualcomm\",", "")
        val found = problems(text)
        assertThat(found.map { it.pointer }).containsExactly("")
        assertThat(found.single().message).contains("\"chipset\"")
    }

    @Test
    fun unknownKeysAreRefusedAtTheirPointer() {
        assertThat(pointers(ProfileFixtures.profileJson(extra = "\"surprise\": 1"))).containsExactly("/surprise")
        val nested = edited("'transports': { 'diag': 'qrtr' }", "'transports': { 'diag': 'qrtr', 'x/y': 1 }")
        assertThat(pointers(nested)).containsExactly("/transports/x~1y")
    }

    @Test
    fun onlySchemaVersionOneIsAccepted() {
        assertThat(pointers(edited("'schemaVersion': 1", "'schemaVersion': 2"))).containsExactly("/schemaVersion")
        assertThat(pointers(edited("'schemaVersion': 1", "'schemaVersion': '1'"))).containsExactly("/schemaVersion")
    }

    @Test
    fun badShaGuidAndIdAreRefusedAtTheirPointer() {
        val badSha = ProfileFixtures.profileJson().replace(
            "0000000000000000000000000000000000000000000000000000000000000001",
            "000000000000000000000000000000000000000000000000000000000000001",
        )
        assertThat(pointers(badSha)).containsExactly("/qdb/qdbs/0/sha256")
        val upperGuid = edited("00000000000040008000000000000001", "0000000000004000800000000000000A")
        assertThat(pointers(upperGuid)).containsExactly("/qdb/qdbs/0/guid")
        assertThat(pointers(ProfileFixtures.profileJson(id = "Test Phone"))).containsExactly("/profile")
    }

    @Test
    fun nvEntryWithoutEncodingAppliesOrRevertIsRefused() {
        listOf("encoding", "applies", "revert").forEach { key ->
            val text = ProfileFixtures.profileJson().replace(Regex(",\\s*\"$key\": \"[a-z0-9_]+\""), "")
            val found = problems(text)
            assertThat(found.map { it.pointer }).containsExactly("/nv_allowlist/0")
            assertThat(found.single().message).contains("\"$key\"")
        }
    }

    @Test
    fun nvValuesOutOfRangeAreRefused() {
        assertThat(pointers(nv(applies = "sometimes"))).containsExactly("/nv_allowlist/0/applies")
        assertThat(pointers(nv(revert = "forget"))).containsExactly("/nv_allowlist/0/revert")
        assertThat(pointers(nv(maxBytes = "0"))).containsExactly("/nv_allowlist/0/max_bytes")
        assertThat(pointers(nv(maxBytes = "65537"))).containsExactly("/nv_allowlist/0/max_bytes")
        assertThat(pointers(nv(maxBytes = "1.5"))).containsExactly("/nv_allowlist/0/max_bytes")
        assertThat(parsed(nv(maxBytes = "65536")).nvAllowList.single().maxBytes).isEqualTo(65536)
    }

    @Test
    fun nvPathsMustBeCanonical() {
        val bad = listOf(
            "/nv/../efs",
            "/nv//item",
            "/nv/item/",
            "nv/item",
            "/nv/./item",
            "/nv/.hidden",
            "/",
            "/nv/it em",
        )
        bad.forEach { path ->
            assertThat(pointers(nv(path = path))).containsExactly("/nv_allowlist/0/path")
        }
        val good = "/nv/item_files/a.b-c"
        assertThat(parsed(nv(path = good)).nvAllowList.single().path).isEqualTo(good)
    }

    @Test
    fun writableDefaultsToTrueAndCanBeFalse() {
        assertThat(parsed(nv()).nvAllowList.single().writable).isTrue()
        assertThat(parsed(nv(writable = "false")).nvAllowList.single().writable).isFalse()
        assertThat(pointers(nv(writable = "\"no\""))).containsExactly("/nv_allowlist/0/writable")
    }

    @Test
    fun duplicateAllowListPathsAreRefused() {
        val entry = nvEntry()
        val text = ProfileFixtures.profileJson(nvAllowList = "[$entry, $entry]")
        assertThat(pointers(text)).containsExactly("/nv_allowlist/1/path")
    }

    @Test
    fun reversedRangesAreRefused() {
        val ssid = edited("{ 'first': 3000, 'last': 3013 }", "{ 'first': 3013, 'last': 3000 }")
        assertThat(pointers(ssid)).containsExactly("/mask_sets/research/ssid_ranges/0")
        val codes = ProfileFixtures.profileJson().replace(
            "\"minimal\": { \"ssids\": [{ \"ssid\": 3000 }] }",
            "\"minimal\": { \"log_codes\": [{ \"first\": 2, \"last\": 1 }] }",
        )
        assertThat(pointers(codes)).containsExactly("/mask_sets/minimal/log_codes/0")
    }

    @Test
    fun aMaskSetCanCarryTheMtraceClientTable() {
        val text = edited(
            "'minimal': { 'ssids': [{ 'ssid': 3000 }] }",
            "'minimal': { 'mtrace_clients': [" +
                "{ 'client': 13, 'level_mask': 3 }, { 'client': 83, 'level_mask': 0 }] }",
        )
        assertThat(parsed(text).maskSets.minimal.mtraceClients)
            .containsExactly(MtraceClientLevel(13, 3), MtraceClientLevel(83, 0)).inOrder()
        assertThat(parsed(ProfileFixtures.profileJson()).maskSets.minimal.mtraceClients).isEmpty()

        val twice = text.replace("\"client\": 83", "\"client\": 13")
        assertThat(pointers(twice)).containsExactly("/mask_sets/minimal/mtrace_clients/1")
        val tooBig = text.replace("\"level_mask\": 3 }", "\"level_mask\": 65536 }")
        assertThat(pointers(tooBig)).containsExactly("/mask_sets/minimal/mtrace_clients/0/level_mask")
        val extra = text.replace("\"client\": 13,", "\"client\": 13, \"name\": \"x\",")
        assertThat(pointers(extra)).isNotEmpty()
    }

    @Test
    fun theMtraceClientTableHoldsAtMost256Clients() {
        fun table(count: Int): String =
            (0 until count).joinToString(",", "'mtrace_clients': [", "]") { "{ 'client': $it, 'level_mask': 0 }" }

        val full = edited("'minimal': { 'ssids': [{ 'ssid': 3000 }] }", "'minimal': { ${table(256)} }")
        assertThat(parsed(full).maskSets.minimal.mtraceClients).hasSize(256)

        val over = edited("'minimal': { 'ssids': [{ 'ssid': 3000 }] }", "'minimal': { ${table(257)} }")
        assertThat(pointers(over)).containsExactly("/mask_sets/minimal/mtrace_clients")

        val missingLevel = edited(
            "'minimal': { 'ssids': [{ 'ssid': 3000 }] }",
            "'minimal': { 'mtrace_clients': [{ 'client': 13 }] }",
        )
        assertThat(pointers(missingLevel)).containsExactly("/mask_sets/minimal/mtrace_clients/0")
    }

    @Test
    fun maskSetsKeepLevelMasksAndNeedOneKey() {
        val text = edited(
            "'minimal': { 'ssids': [{ 'ssid': 3000 }] }",
            "'minimal': { 'ssids': [{ 'ssid': 3000, 'level_mask': 4294967295 }], " +
                "'log_codes': [{ 'first': 1, 'last': 1 }] }",
        )
        val minimal = parsed(text).maskSets.minimal
        assertThat(minimal.ssids.single().levelMask).isEqualTo(4_294_967_295L)
        assertThat(minimal.logCodes).containsExactly(LogCodeRange(1, 1))
        val empty = edited("'minimal': { 'ssids': [{ 'ssid': 3000 }] }", "'minimal': {}")
        assertThat(pointers(empty)).containsExactly("/mask_sets/minimal")
        val overU32 = text.replace("4294967295", "4294967296")
        assertThat(pointers(overU32)).containsExactly("/mask_sets/minimal/ssids/0/level_mask")
        val dupSsid = edited("'ssids': [{ 'ssid': 3000 }] }", "'ssids': [{ 'ssid': 3000 }, { 'ssid': 3000 }] }")
        assertThat(pointers(dupSsid)).containsExactly("/mask_sets/minimal/ssids/1", "/mask_sets/standard/ssids/1")
    }

    @Test
    fun duplicateItemsInUniqueListsAreRefused() {
        val models = ProfileFixtures.profileJson(models = listOf("TM-1", "TM-1"))
        assertThat(pointers(models)).containsExactly("/match/model/1")
    }

    @Test
    fun listLimitsAreEnforced() {
        assertThat(pointers(ProfileFixtures.profileJson(models = emptyList()))).containsExactly("/match/model")
        val many = (1..33).map { "TM-$it" }
        assertThat(pointers(ProfileFixtures.profileJson(models = many))).containsExactly("/match/model")
    }

    @Test
    fun modemSubsystemsAreOptionalLowerCaseTokens() {
        assertThat(parsed(ProfileFixtures.profileJson()).modemSubsystems).isEmpty()
        val listed = parsed(edited("'quirks': []", "'quirks': [], 'modem_subsystems': ['mss', 'modem']"))
        assertThat(listed.modemSubsystems).containsExactly("mss", "modem").inOrder()
        assertThat(parsed(edited("'quirks': []", "'quirks': [], 'modem_subsystems': []")).modemSubsystems).isEmpty()
        val upper = edited("'quirks': []", "'quirks': [], 'modem_subsystems': ['MSS']")
        assertThat(pointers(upper)).containsExactly("/modem_subsystems/0")
        val duplicate = edited("'quirks': []", "'quirks': [], 'modem_subsystems': ['mss', 'mss']")
        assertThat(pointers(duplicate)).containsExactly("/modem_subsystems/1")
        val notList = edited("'quirks': []", "'quirks': [], 'modem_subsystems': 'mss'")
        assertThat(pointers(notList)).containsExactly("/modem_subsystems")
        val many = (1..9).joinToString(", ") { "'s$it'" }
        val tooMany = edited("'quirks': []", "'quirks': [], 'modem_subsystems': [$many]")
        assertThat(pointers(tooMany)).containsExactly("/modem_subsystems")
    }

    @Test
    fun theDeviceListsAreOptionalAndEmptyByDefault() {
        val p = parsed(ProfileFixtures.profileJson())
        assertThat(p.unsupportedRequests).isEmpty()
        assertThat(p.qrtrNotOnModem).isEmpty()
        assertThat(p.uplinkSetupLength).isNull()
    }

    @Test
    fun theUplinkSetupLengthIsAnOptionalWholeNumberInRange() {
        val ok = parsed(edited("'quirks': []", "'quirks': [], 'uplink_setup_length': 53"))
        assertThat(ok.uplinkSetupLength).isEqualTo(53)
        assertThat(parsed(edited("'quirks': []", "'quirks': [], 'uplink_setup_length': 1")).uplinkSetupLength).isEqualTo(1)
        assertThat(parsed(edited("'quirks': []", "'quirks': [], 'uplink_setup_length': 65535")).uplinkSetupLength)
            .isEqualTo(65535)
        for (bad in listOf("0", "-1", "65536", "1.5", "'53'", "true", "null", "[53]")) {
            val text = edited("'quirks': []", "'quirks': [], 'uplink_setup_length': $bad")
            assertThat(pointers(text)).containsExactly("/uplink_setup_length")
        }
    }

    @Test
    fun unsupportedRequestsAreKnownKindsWithoutDuplicates() {
        val listed = parsed(edited("'quirks': []", "'quirks': [], 'unsupported_requests': ['nas_subscription_bind']"))
        assertThat(listed.unsupportedRequests).containsExactly(ProfileRequest.NAS_SUBSCRIPTION_BIND)
        val unknown = edited("'quirks': []", "'quirks': [], 'unsupported_requests': ['something_else']")
        assertThat(pointers(unknown)).containsExactly("/unsupported_requests/0")
        val duplicate = edited(
            "'quirks': []",
            "'quirks': [], 'unsupported_requests': ['nas_subscription_bind', 'nas_subscription_bind']",
        )
        assertThat(pointers(duplicate)).containsExactly("/unsupported_requests/1")
    }

    @Test
    fun unsupportedCapabilitiesAreAbsentByDefault() {
        assertThat(parsed(ProfileFixtures.profileJson()).unsupportedCapabilities).isEmpty()
        val empty = parsed(edited("'quirks': []", "'quirks': [], 'unsupported_capabilities': []"))
        assertThat(empty.unsupportedCapabilities).isEmpty()
    }

    @Test
    fun unsupportedCapabilitiesKeepIdAndReasonInFileOrder() {
        val listed = parsed(
            edited(
                "'quirks': []",
                "'quirks': [], 'unsupported_capabilities': [" +
                    "{ 'id': 'ctl.cipher.require', 'reason': 'modem_unsupported' }," +
                    "{ 'id': 'oem.testmaker.extra_signal', 'reason': 'oem_absent' }]",
            ),
        )
        assertThat(listed.unsupportedCapabilities).containsExactly(
            ProfileUnsupportedCapability("ctl.cipher.require", UnsupportedReason.MODEM_UNSUPPORTED),
            ProfileUnsupportedCapability("oem.testmaker.extra_signal", UnsupportedReason.OEM_ABSENT),
        ).inOrder()
    }

    @Test
    fun everyUnsupportedReasonMapsToAnExistingReasonText() {
        val reasons = UnsupportedReason.entries.map { it.reasonKey }
        assertThat(reasons).containsNoDuplicates()
        reasons.forEach { assertThat(it).matches("^cap_reason_[a-z0-9_]+$") }
    }

    @Test
    fun unsupportedCapabilitiesRefuseBadEntries() {
        fun withList(items: String) = edited("'quirks': []", "'quirks': [], 'unsupported_capabilities': $items")
        val badReason = withList("[{ 'id': 'ctl.cipher.require', 'reason': 'because' }]")
        assertThat(pointers(badReason)).containsExactly("/unsupported_capabilities/0/reason")
        val badId = withList("[{ 'id': 'cipher.require', 'reason': 'modem_unsupported' }]")
        assertThat(pointers(badId)).containsExactly("/unsupported_capabilities/0/id")
        val upperId = withList("[{ 'id': 'ctl.Cipher', 'reason': 'modem_unsupported' }]")
        assertThat(pointers(upperId)).containsExactly("/unsupported_capabilities/0/id")
        val noReason = withList("[{ 'id': 'ctl.cipher.require' }]")
        assertThat(pointers(noReason)).containsExactly("/unsupported_capabilities/0")
        val extraKey = withList("[{ 'id': 'ctl.cipher.require', 'reason': 'oem_absent', 'note': 'x' }]")
        assertThat(pointers(extraKey)).containsExactly("/unsupported_capabilities/0/note")
        val notObject = withList("['ctl.cipher.require']")
        assertThat(pointers(notObject)).containsExactly("/unsupported_capabilities/0")
        val notList = withList("{ 'id': 'ctl.cipher.require', 'reason': 'oem_absent' }")
        assertThat(pointers(notList)).containsExactly("/unsupported_capabilities")
        val duplicate = withList(
            "[{ 'id': 'ctl.cipher.require', 'reason': 'oem_absent' }," +
                "{ 'id': 'ctl.cipher.require', 'reason': 'modem_unsupported' }]",
        )
        assertThat(pointers(duplicate)).containsExactly("/unsupported_capabilities/1/id")
    }

    @Test
    fun unsupportedCapabilitiesHaveAnUpperBound() {
        val many = (0 until 65).joinToString(",") { "{ 'id': 'ctl.item_$it', 'reason': 'modem_unsupported' }" }
        val text = edited("'quirks': []", "'quirks': [], 'unsupported_capabilities': [$many]")
        assertThat(pointers(text)).containsExactly("/unsupported_capabilities")
    }

    @Test
    fun qrtrNotOnModemIsAListOfTokens() {
        val listed = parsed(edited("'quirks': []", "'quirks': [], 'qrtr_not_on_modem': ['rmtfs', 'tftp']"))
        assertThat(listed.qrtrNotOnModem).containsExactly("rmtfs", "tftp").inOrder()
        val upper = edited("'quirks': []", "'quirks': [], 'qrtr_not_on_modem': ['RMTFS']")
        assertThat(pointers(upper)).containsExactly("/qrtr_not_on_modem/0")
        val duplicate = edited("'quirks': []", "'quirks': [], 'qrtr_not_on_modem': ['tftp', 'tftp']")
        assertThat(pointers(duplicate)).containsExactly("/qrtr_not_on_modem/1")
    }

    @Test
    fun aRemovedNflogGroupsKeyIsIgnoredAsInTheBridge() {
        val old = edited("'quirks': []", "'quirks': [], 'nflog_groups': { 'observe': 51, 'reject': 52 }")
        // The file parses: the key is no problem.
        parsed(old)
    }

    @Test
    fun anotherUnknownTopLevelKeyIsStillAProblem() {
        val other = edited("'quirks': []", "'quirks': [], 'nflog_group_ids': [51]")
        assertThat(pointers(other)).containsExactly("/nflog_group_ids")
    }

    @Test
    fun gpsConfAcceptsAPathOrAnObject() {
        val text = edited(
            "'gps_conf': []",
            "'gps_conf': ['/vendor/etc/gps.conf', { 'path': '/vendor/etc/b.conf', 'verified': true }]",
        )
        assertThat(parsed(text).gpsConf).containsExactly(
            GpsConfFile("/vendor/etc/gps.conf", verified = false),
            GpsConfFile("/vendor/etc/b.conf", verified = true),
        ).inOrder()
        val bad = edited("'gps_conf': []", "'gps_conf': ['/vendor/../etc', 5]")
        assertThat(pointers(bad)).containsExactly("/gps_conf/0", "/gps_conf/1")
    }

    @Test
    fun gpsConfReadsTheRoleTheLabelAndWhenAChangeAppliesWithDefaults() {
        val text = edited(
            "'gps_conf': []",
            "'gps_conf': [" +
                "{ 'path': '/odm/etc/gps.conf' }, " +
                "{ 'path': '/system/etc/gps_debug.conf', 'role': 'framework', " +
                "'selinux_label': 'u:object_r:system_file:s0', 'applies': 'live' }]",
        )
        assertThat(parsed(text).gpsConf).containsExactly(
            GpsConfFile("/odm/etc/gps.conf", verified = false),
            GpsConfFile(
                "/system/etc/gps_debug.conf",
                verified = false,
                role = GpsConfRole.FRAMEWORK,
                selinuxLabel = "u:object_r:system_file:s0",
                applies = GpsConfApplies.LIVE,
            ),
        ).inOrder()
        val first = parsed(text).gpsConf.first()
        assertThat(first.role).isEqualTo(GpsConfRole.HAL_GPS)
        assertThat(first.applies).isEqualTo(GpsConfApplies.REBOOT)
        assertThat(first.selinuxLabel).isNull()
    }

    @Test
    fun gpsConfRefusesAnUnknownRoleABadLabelAndAnUnknownApplies() {
        val bad = edited(
            "'gps_conf': []",
            "'gps_conf': [" +
                "{ 'path': '/a/gps.conf', 'role': 'modem' }, " +
                "{ 'path': '/b/gps.conf', 'selinux_label': 'u:r:magisk:s0' }, " +
                "{ 'path': '/c/gps.conf', 'applies': 'now' }]",
        )
        assertThat(pointers(bad)).containsExactly(
            "/gps_conf/0/role",
            "/gps_conf/1/selinux_label",
            "/gps_conf/2/applies",
        )
    }

    @Test
    fun oemValuesAreIdsOrTexts() {
        val text = edited("'oem': {}", "'oem': { 'test_oem': { 'ids': { 'a': 1 }, 'names': ['x'] } }")
        assertThat(parsed(text).oem.getValue("test_oem")).containsExactly(
            "ids",
            OemValue.Ids(mapOf("a" to 1L)),
            "names",
            OemValue.Texts(listOf("x")),
        )
        val bad = edited("'oem': {}", "'oem': { 'test_oem': { 'Bad': 1, 'n': 2 } }")
        assertThat(pointers(bad)).containsExactly("/oem/test_oem/Bad", "/oem/test_oem/n")
    }

    @Test
    fun aProfileWithoutPerTypeLogStatesTakesTheProfileValueForEveryType() {
        val profile = parsed(ProfileFixtures.profileJson())

        assertThat(profile.otaRats).isEmpty()
        OtaRat.entries.forEach { assertThat(profile.otaLogsOf(it)).isEqualTo(profile.otaLogs) }
    }

    @Test
    fun perTypeLogStatesOverrideTheProfileValue() {
        val text = edited(
            "'ota_logs': 'unknown'",
            "'ota_logs': 'encrypted', 'ota_rats': { 'lte': 'plaintext', 'gsm': 'plaintext' }",
        )
        val profile = parsed(text)

        assertThat(profile.otaRats)
            .containsExactly(OtaRat.LTE, OtaLogs.PLAINTEXT, OtaRat.GSM, OtaLogs.PLAINTEXT)
        assertThat(profile.otaLogsOf(OtaRat.LTE)).isEqualTo(OtaLogs.PLAINTEXT)
        assertThat(profile.otaLogsOf(OtaRat.NR)).isEqualTo(OtaLogs.ENCRYPTED)
        assertThat(profile.allOtaEncrypted).isFalse()
        // The profile value alone, with no per-type value, stays all encrypted.
        assertThat(profile.copy(otaRats = emptyMap()).allOtaEncrypted).isTrue()
    }

    @Test
    fun aBadPerTypeLogStateIsRefusedAtItsPointer() {
        val badValue = edited("'ota_logs': 'unknown'", "'ota_logs': 'unknown', 'ota_rats': { 'lte': 'clear' }")
        assertThat(pointers(badValue)).containsExactly("/ota_rats/lte")
        val badKey = edited("'ota_logs': 'unknown'", "'ota_logs': 'unknown', 'ota_rats': { 'wifi': 'plaintext' }")
        assertThat(pointers(badKey)).containsExactly("/ota_rats/wifi")
        val badType = edited("'ota_logs': 'unknown'", "'ota_logs': 'unknown', 'ota_rats': ['lte']")
        assertThat(pointers(badType)).containsExactly("/ota_rats")
    }

    @Test
    fun aWrongTypeIsRefusedAtItsPointer() {
        assertThat(pointers(edited("'ota_logs': 'unknown'", "'ota_logs': 1"))).containsExactly("/ota_logs")
        assertThat(pointers(edited("'qrtr_services': { 'nas': 3 }", "'qrtr_services': { 'nas': -1 }")))
            .containsExactly("/qrtr_services/nas")
        assertThat(pointers(edited("'transports': { 'diag': 'qrtr' }", "'transports': null")))
            .containsExactly("/transports")
    }

    @Test
    fun theNumberOfProblemsIsCapped() {
        val extras = (1..200).joinToString(",") { "\"x$it\": 1" }
        assertThat(problems(ProfileFixtures.profileJson(extra = extras))).hasSize(DeviceProfileParser.MAX_PROBLEMS)
    }

    private fun nvEntry(
        path: String = "/nv/item_files/test/feature_flag",
        maxBytes: String = "1",
        applies: String = "on_modem_restart",
        revert: String = "restore_prev",
        writable: String? = null,
    ): String = """
        {
          "path": "$path",
          "encoding": "u8_bool",
          "max_bytes": $maxBytes,
          ${if (writable == null) "" else "\"writable\": $writable,"}
          "applies": "$applies",
          "revert": "$revert"
        }
    """.trimIndent()

    private fun nv(
        path: String = "/nv/item_files/test/feature_flag",
        maxBytes: String = "1",
        applies: String = "on_modem_restart",
        revert: String = "restore_prev",
        writable: String? = null,
    ): String = ProfileFixtures.profileJson(nvAllowList = "[${nvEntry(path, maxBytes, applies, revert, writable)}]")
}
