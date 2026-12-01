package dev.nightjar.mast.dal.registry.probe.draft

import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonValue
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.Evidence
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReport
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.arr
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.bool
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.boolOrNull
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.num
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.obj
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.str
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.strOrNull
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.strings

/** Everything that the draft is made from. The drafter collects it; the builder only formats it. */
internal class DraftInputs(
    val manufacturer: String?,
    val model: String?,
    val fingerprint: String?,
    val buildId: String?,
    val report: ProbeReport,
    val qrtrListed: Set<Long>?,
    val efsTree: EfsTree,
    val oemRil: OemRilSurface,
    val qdbIdentity: QdbIdentity?,
    val f3MapId: String?,
    val bridge: BridgeIntegrity?,
    val appDebuggable: Boolean,
    val createdAtMs: Long,
)

/** Why the draft is not ready to ship as a profile, as stable keys. A draft with warnings still runs at T3. */
enum class DraftWarning(val key: String) {
    /** The phone gave no manufacturer or model, so `match` holds placeholders. */
    MATCH_UNKNOWN("match_unknown"),

    /** The chipset maker is not one that a modem backend supports. */
    CHIPSET_UNSUPPORTED("chipset_unsupported"),

    /** The QRTR service list did not answer. */
    QRTR_UNKNOWN("qrtr_unknown"),

    /** The modem message database GUID or digest is not known. */
    QDB_IDENTITY_UNKNOWN("qdb_identity_unknown"),

    /** No F3 map lists the database digest. Add an F3 map for this modem build family. */
    F3_MAP_MISSING("f3_map_missing"),

    /** The modem file tree did not answer. */
    EFS_TREE_UNREAD("efs_tree_unread"),

    /** The modem file tree walk was cut: by the entry limit, a time limit or folders that failed. */
    EFS_TREE_PARTIAL("efs_tree_partial"),

    /** Neither the binder service list nor the VINTF manifest answered. */
    OEM_RIL_UNREAD("oem_ril_unread"),

    /** The allow-list is empty, so no protective write is possible until it is verified. */
    NV_ALLOWLIST_EMPTY("nv_allowlist_empty"),

    /** The bridge signature is not a known release signature on a release build. The CLI refuses. */
    BRIDGE_NOT_TRUSTED("bridge_not_trusted"),
}

/** The draft as a JSON tree, with its warnings. */
internal class DraftDocument(
    val json: JsonObject,
    val profileId: String,
    val warnings: List<DraftWarning>,
    val bridgeTrusted: Boolean,
)

/**
 * Formats [DraftInputs] into the draft document:
 * `{"format": 1, "kind": "nightjar_probe_draft", "profile": {...}, "probe": {...}}`.
 *
 * The `profile` part has the shape of a device profile. The `probe` part holds the evidence that a
 * profile has no place for: DIAG reachability, the radio interface, the modem file tree, the OEM
 * RIL surface, the known database and the bridge signature. Pure and never throws.
 */
internal object DraftProfileBuilder {
    const val FORMAT: Long = 1
    const val KIND: String = "nightjar_probe_draft"
    const val UNKNOWN_ID: String = "unknown-phone"

    /** The backend of a draft profile when no modem backend supports the chipset family. */
    private const val FRAMEWORK_BACKEND: String = "aosp"

    /** The chipset token when the chipset family is not known. */
    const val UNKNOWN_CHIPSET: String = "unknown"

    private const val MAX_U32: Long = 0xFFFF_FFFFL
    private const val MAX_QRTR_HINTS: Int = 64
    private const val MAX_ID_CHARS: Int = 64
    private val GUID = Regex("[0-9a-f]{32}")
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val QDB_PATH = Regex("[A-Za-z0-9_./-]{1,256}")

    /**
     * Builds the draft. [chipsets] gives the chipset family: its id, its modem backend, its DIAG
     * service and the usual names of its QRTR services.
     */
    fun build(input: DraftInputs, chipsets: ChipsetCatalog): DraftDocument {
        val warnings = linkedSetOf<DraftWarning>()
        val report = input.report

        val manufacturer = Evidence.clean(input.manufacturer)
        val model = Evidence.clean(input.model)
        if (manufacturer == null || model == null) warnings.add(DraftWarning.MATCH_UNKNOWN)
        val profileId = profileId(manufacturer, model)
        val prefix = fingerprintPrefix(Evidence.clean(input.fingerprint))
        val match = obj(
            "manufacturer" to str(manufacturer ?: "unknown"),
            "model" to strings(listOf(model ?: "unknown")),
            "fingerprint_prefix" to strings(listOfNotNull(prefix)),
        )

        val listed = input.qrtrListed?.filter { it in 0..MAX_U32 }?.sorted()
        if (listed == null) warnings.add(DraftWarning.QRTR_UNKNOWN)
        // The maker property decides. A DIAG service answer names the family when the property does not.
        val family = chipsets.byMaker(report.facts.socManufacturer) ?: listed?.let { chipsets.byDiagService(it) }
        val chipset = family?.chipset ?: UNKNOWN_CHIPSET
        if (family?.hasModemBackend != true) warnings.add(DraftWarning.CHIPSET_UNSUPPORTED)
        val backend = family?.modemBackend ?: FRAMEWORK_BACKEND

        val diagReachable = report.status(ProbeCheck.DIAG) == CheckStatus.SUPPORTED
        val diagService = family?.diagQrtrService
        val diagTransport = if (listed != null && diagService != null && diagService in listed) "qrtr" else "unknown"
        val hints = LinkedHashMap<String, JsonValue>()
        // The DIAG service is a transport, not a service hint.
        listed.orEmpty().filter { it != diagService }.take(MAX_QRTR_HINTS).forEach { n ->
            hints[family?.qrtrNames?.get(n) ?: "svc_$n"] = num(n)
        }

        val qdb = qdbPart(input, warnings)

        val tree = input.efsTree
        if (tree.root != null && !tree.rootListed) warnings.add(DraftWarning.EFS_TREE_UNREAD)
        if (tree.rootListed && (tree.truncated > 0 || tree.timedOut || tree.failedDirs > 0)) {
            warnings.add(DraftWarning.EFS_TREE_PARTIAL)
        }
        val ril = input.oemRil
        if (!ril.serviceListRead && !ril.vintfRead) warnings.add(DraftWarning.OEM_RIL_UNREAD)
        warnings.add(DraftWarning.NV_ALLOWLIST_EMPTY)

        // Unknown never reads as trusted: on a release build only a known release signature passes.
        val bridge = input.bridge
        val bridgeTrusted = input.appDebuggable || (bridge?.releaseSigned == true && bridge.debugKey == false)
        if (!bridgeTrusted) warnings.add(DraftWarning.BRIDGE_NOT_TRUSTED)

        val maskSet = obj("base" to str("vendor_default"))
        val profile = obj(
            "schemaVersion" to num(1),
            "profile" to str(profileId),
            "version" to num(1),
            "match" to match,
            "chipset" to str(chipset),
            "backend" to str(backend),
            "tier_hint" to str("draft"),
            "transports" to obj("diag" to str(diagTransport)),
            "qrtr_services" to obj(hints),
            "qdb" to qdb.profilePart,
            "ota_logs" to str(report.facts.otaLogMode.key),
            "mask_sets" to obj("minimal" to maskSet, "standard" to maskSet, "research" to maskSet),
            "nv_allowlist" to arr(emptyList()),
            "backup_partitions" to arr(emptyList()),
            "gps_conf" to arr(emptyList()),
            "oem" to obj(),
            "quirks" to arr(emptyList()),
        )

        val probe = obj(
            "created_at_ms" to num(input.createdAtMs),
            "build_id" to strOrNull(Evidence.clean(input.buildId)),
            "ext_build_id" to strOrNull(report.facts.extBuildId),
            "board_platform" to strOrNull(report.facts.boardPlatform),
            "soc_manufacturer" to strOrNull(report.facts.socManufacturer),
            "diag" to obj(
                "reachable" to bool(diagReachable),
                "status" to str(report.status(ProbeCheck.DIAG).key),
                "evidence" to str(report.result(ProbeCheck.DIAG).evidence),
            ),
            "qrtr_listed" to arr(listed.orEmpty().map(::num)),
            "radio_interface" to obj(
                "status" to str(report.status(ProbeCheck.RADIO_INTERFACE).key),
                "version" to strOrNull(report.facts.radioInterfaceVersion),
                "apis" to obj(
                    report.facts.radioApis.entries
                        .filter { Evidence.isValidApiName(it.key) }
                        .sortedBy { it.key }
                        .associate { (name, result) -> name to str(result.key) },
                ),
            ),
            "efs_tree" to obj(
                "root" to strOrNull(tree.root),
                "max_depth" to num(tree.maxDepth.toLong()),
                "root_listed" to bool(tree.rootListed),
                "entries" to arr(
                    tree.entries.map { obj("path" to str(it.path), "dir" to bool(it.isDirectory)) },
                ),
                "truncated" to num(tree.truncated.toLong()),
                "bad_names" to num(tree.badNames.toLong()),
                "failed_dirs" to num(tree.failedDirs.toLong()),
                "skipped_dirs" to num(tree.skippedDirs.toLong()),
                "timed_out" to bool(tree.timedOut),
            ),
            "oem_ril" to obj(
                "ril_services" to strings(ril.rilServices),
                "oem_hook_interfaces" to strings(ril.oemHookInterfaces),
                "service_list_read" to bool(ril.serviceListRead),
                "vintf_read" to bool(ril.vintfRead),
                "dropped" to num(ril.dropped.toLong()),
            ),
            "qdb" to qdb.probePart,
            "bridge" to obj(
                "release_signed" to boolOrNull(bridge?.releaseSigned),
                "debug_key" to boolOrNull(bridge?.debugKey),
                "app_debuggable" to bool(input.appDebuggable),
                "trusted" to bool(bridgeTrusted),
            ),
            "checks" to arr(
                report.checks.map { c ->
                    obj("check" to str(c.check.key), "status" to str(c.status.key), "evidence" to str(c.evidence))
                },
            ),
            "limits" to strings(report.limits.map { it.key }),
            "commands_sent" to strings(report.commandsSent),
            "warnings" to strings(warnings.map { it.key }),
        )

        val json = obj(
            "format" to num(FORMAT),
            "kind" to str(KIND),
            "profile" to profile,
            "probe" to probe,
        )
        return DraftDocument(json, profileId, warnings.toList(), bridgeTrusted)
    }

    private class QdbParts(val profilePart: JsonObject, val probePart: JsonObject)

    private fun qdbPart(input: DraftInputs, warnings: MutableSet<DraftWarning>): QdbParts {
        val id = input.qdbIdentity
        val guid = id?.guid?.takeIf { GUID.matches(it) }
        val sha256 = id?.sha256?.takeIf { SHA256.matches(it) }
        val buildId = Evidence.clean(id?.buildId) ?: input.report.facts.extBuildId
        val path = id?.path?.takeIf { QDB_PATH.matches(it) && ".." !in it }
        if (guid == null || sha256 == null) warnings.add(DraftWarning.QDB_IDENTITY_UNKNOWN)
        val mapId = input.f3MapId?.takeIf { sha256 != null }
        if (mapId == null) warnings.add(DraftWarning.F3_MAP_MISSING)

        val known = LinkedHashMap<String, JsonValue>()
        buildId?.let { known["build_id"] = str(it) }
        sha256?.let { known["sha256"] = str(it) }
        guid?.let { known["guid"] = str(it) }

        val profileMembers = LinkedHashMap<String, JsonValue>()
        profileMembers["source"] = str("modem_partition")
        path?.let { profileMembers["path"] = str(it) }
        mapId?.let { profileMembers["f3_map"] = str(it) }
        val entries = if (guid != null && sha256 != null) {
            val entry = LinkedHashMap<String, JsonValue>()
            entry["guid"] = str(guid)
            entry["sha256"] = str(sha256)
            buildId?.let { entry["build_id"] = str(it) }
            entry["role"] = str("main")
            listOf(obj(entry))
        } else {
            emptyList()
        }
        profileMembers["qdbs"] = arr(entries)
        val probePart = obj(
            "status" to strOrNull(input.report.facts.qdbStatus?.name?.lowercase()),
            "known" to arr(if (known.isEmpty()) emptyList() else listOf(obj(known))),
        )
        return QdbParts(obj(profileMembers), probePart)
    }

    /** The profile id: manufacturer and model in lower case, joined by a hyphen. */
    fun profileId(manufacturer: String?, model: String?): String {
        if (manufacturer == null || model == null) return UNKNOWN_ID
        val slug = "$manufacturer-$model".lowercase()
            .map { if (it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-') it else '-' }
            .joinToString("")
            .replace(Regex("-+"), "-")
            .trim('-', '.', '_')
            .take(MAX_ID_CHARS)
            .trimEnd('-', '.', '_')
        return if (slug.isEmpty() || !slug.first().isLetterOrDigit()) UNKNOWN_ID else slug
    }

    /** The first two parts of the fingerprint (brand and product), for example `OnePlus/CPH2649`. */
    fun fingerprintPrefix(fingerprint: String?): String? {
        if (fingerprint == null) return null
        val parts = fingerprint.split('/')
        if (parts.size < 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null
        return "${parts[0]}/${parts[1]}"
    }

    /** The chipset token from the chipset maker property. A maker that no family names gives "unknown". */
    fun chipsetOf(maker: String?, chipsets: ChipsetCatalog): String =
        chipsets.byMaker(maker)?.chipset ?: UNKNOWN_CHIPSET
}
