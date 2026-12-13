package dev.nightjar.mast.dal.registry.profile

/**
 * One device profile, typed. It mirrors `schema/device-profile.schema.json` key for key.
 * [DeviceProfileParser] makes it and refuses every file that the schema refuses, so code that gets
 * an instance can trust each field's range.
 *
 * @property schemaVersion The schema version. Always [DeviceProfileParser.SCHEMA_VERSION].
 * @property profile The profile id. It is the file name without `.json`.
 * @property version The revision of this profile.
 * @property match How the running phone selects this profile.
 * @property chipset The chipset family token.
 * @property backend The backend token.
 * @property oemExtension The OEM extension token, or null.
 * @property tierHint The tier hint token, or null.
 * @property transports The modem transports.
 * @property qrtrServices QRTR service name to service number. Hints only.
 * @property qdb Where the modem message database comes from.
 * @property otaLogs Whether over-the-air logs are encrypted.
 * @property maskSets The three DIAG log mask sets.
 * @property nvAllowList The only modem setting files that a guarded write may change. Paths are
 *   unique.
 * @property backupPartitions The partitions to copy before a write.
 * @property gpsConf The GNSS configuration files.
 * @property oem OEM extension data: extension name to item name to value.
 * @property quirks Known device quirks.
 * @property modemSubsystems The kernel subsystem names of the modem processor, lower case, as a
 *   subsystem restart names them. Empty when the profile does not know them, so no restart is
 *   taken as a modem restart.
 * @property unsupportedRequests Request kinds that this phone's firmware refuses. The bridge never
 *   sends them. Empty when none is known. Unique.
 * @property qrtrNotOnModem Names from [qrtrServices] that this phone does not offer on the modem
 *   node, so a missing one is no drift. Empty when none is known. Unique.
 * @property uplinkSetupLength The inner length of the modem log header of the uplink connection setup
 *   message on this phone, or null when it is not known. The identity exposure analyzer counts the
 *   log headers of this length as connection setups. Without it the analyzer uses the default length
 *   of the chipset family, if the chipset data has one.
 * @property unsupportedCapabilities The capabilities that this phone is known not to support, each
 *   with a reason. The capability merge declares each one unavailable. Empty when none is known.
 *   One entry per capability ID.
 * @property otaRats The over-the-air log state of single network types, for a phone that logs one
 *   network type in plain text and another encrypted. A network type that is not in the map takes
 *   the value of [otaLogs]. Empty when the profile gives no per-type values.
 */
data class DeviceProfile(
    val schemaVersion: Int,
    val profile: String,
    val version: Int,
    val match: ProfileMatch,
    val chipset: String,
    val backend: String,
    val oemExtension: String?,
    val tierHint: String?,
    val transports: ProfileTransports,
    val qrtrServices: Map<String, Long>,
    val qdb: ProfileQdb,
    val otaLogs: OtaLogs,
    val maskSets: ProfileMaskSets,
    val nvAllowList: List<ProfileNvItem>,
    val backupPartitions: List<String>,
    val gpsConf: List<GpsConfFile>,
    val oem: Map<String, Map<String, OemValue>>,
    val quirks: List<String>,
    val modemSubsystems: List<String> = emptyList(),
    val unsupportedRequests: List<ProfileRequest> = emptyList(),
    val qrtrNotOnModem: List<String> = emptyList(),
    val uplinkSetupLength: Int? = null,
    val unsupportedCapabilities: List<ProfileUnsupportedCapability> = emptyList(),
    val otaRats: Map<OtaRat, OtaLogs> = emptyMap(),
) {
    /** The over-the-air log state of [rat]: its own entry, else the value of [otaLogs]. */
    fun otaLogsOf(rat: OtaRat): OtaLogs = otaRats[rat] ?: otaLogs

    /** True when the logs of every network type are encrypted. Then no plain signalling is visible. */
    val allOtaEncrypted: Boolean
        get() = OtaRat.entries.all { otaLogsOf(it) == OtaLogs.ENCRYPTED }
}

/**
 * A capability that a profile lists as not supported on this phone.
 *
 * @property id The capability ID. It has the form of `CapabilityId.PATTERN`.
 * @property reason Why the phone does not support it.
 */
data class ProfileUnsupportedCapability(val id: String, val reason: UnsupportedReason)

/**
 * The reasons that a profile can give for an unsupported capability. Each maps to the key of a
 * string resource in `strings_registry_reasons.xml`, so the screens show calm, fixed text.
 *
 * @property jsonName The value in the profile file.
 * @property reasonKey The reason key of the capability availability.
 */
enum class UnsupportedReason(val jsonName: String, val reasonKey: String) {
    /** The modem of this phone refuses the setting. */
    MODEM_UNSUPPORTED("modem_unsupported", "cap_reason_modem_unsupported"),

    /** The OEM software that the feature needs is not on this phone. */
    OEM_ABSENT("oem_absent", "cap_reason_oem_absent"),

    /** The modem does not supply diagnostic data. */
    NO_DIAG("no_diag", "cap_reason_no_diag"),

    /** The feature needs a newer Android version. */
    ANDROID_TOO_OLD("android_too_old", "cap_reason_android_too_old"),
}

/** A request kind that a profile can list as refused by the firmware. */
enum class ProfileRequest(val jsonName: String) {
    /** The QMI NAS subscription binding. */
    NAS_SUBSCRIPTION_BIND("nas_subscription_bind"),
}

/**
 * The match block of a profile.
 *
 * @property manufacturer Compared with `Build.MANUFACTURER`, case ignored.
 * @property models Compared with `Build.MODEL`, exact. At least one.
 * @property fingerprintPrefixes Prefixes of `Build.FINGERPRINT`. Empty means any fingerprint.
 */
data class ProfileMatch(val manufacturer: String, val models: List<String>, val fingerprintPrefixes: List<String>)

/**
 * The modem transports of a profile.
 *
 * @property diag The transport name of the DIAG channel.
 * @property diagCmd The QRTR endpoint for DIAG commands, or null.
 * @property dci The QRTR endpoint for DCI, or null.
 * @property logOrder The order in which the bridge tries log sources. Unique names.
 * @property knownModemClients Modem clients that this device is known to run.
 */
data class ProfileTransports(
    val diag: String,
    val diagCmd: DiagCmdEndpoint?,
    val dci: DciEndpoint?,
    val logOrder: List<String>,
    val knownModemClients: List<KnownModemClient>,
)

/** A QRTR endpoint for DIAG commands. Each value is an unsigned 32-bit number. */
data class DiagCmdEndpoint(val svc: Long, val version: Long, val node: Long, val port: Long)

/** A QRTR endpoint for DCI. Each value is an unsigned 32-bit number. */
data class DciEndpoint(val version: Long, val port: Long)

/**
 * A modem client that the device is known to run.
 *
 * @property process a full executable path, or an app process or package name.
 * @property uid the UID that the process must run with, or null when the profile does not pin it.
 * @property verifiedOn the builds on which the client was seen on the device.
 */
data class KnownModemClient(
    val name: String,
    val process: String,
    val uid: Long? = null,
    val verifiedOn: List<String> = emptyList(),
)

/**
 * Where the modem message database comes from.
 *
 * @property source The source kind.
 * @property path The path of the database file on the source. It has no `..` part.
 * @property f3Map The id of the F3 map in `f3maps/`.
 * @property qdbs One entry per known database.
 */
data class ProfileQdb(val source: QdbSource, val path: String, val f3Map: String, val qdbs: List<QdbEntry>)

/** The source kind of the modem message database. */
enum class QdbSource(val jsonName: String) {
    MODEM_PARTITION("modem_partition"),
    MODEM_UPLOAD("modem_upload"),
}

/**
 * One known modem message database.
 *
 * @property guid 32 lower-case hex chars.
 * @property sha256 64 lower-case hex chars.
 * @property buildId The modem build id, or null.
 * @property role The role of this database, or null.
 */
data class QdbEntry(val guid: String, val sha256: String, val buildId: String?, val role: QdbRole?)

/** The role of a modem message database. */
enum class QdbRole(val jsonName: String) {
    MAIN("main"),
    MODEM_OEM("modem_oem"),
}

/** Whether over-the-air logs on this device are encrypted. */
enum class OtaLogs(val jsonName: String) {
    ENCRYPTED("encrypted"),
    PLAINTEXT("plaintext"),
    UNKNOWN("unknown"),
}

/** A network type whose over-the-air log state a profile can give on its own. */
enum class OtaRat(val jsonName: String) {
    LTE("lte"),
    GSM("gsm"),
    UMTS("umts"),
    NR("nr"),
}

/** The three DIAG log mask sets of a profile. */
data class ProfileMaskSets(val minimal: ProfileMaskSet, val standard: ProfileMaskSet, val research: ProfileMaskSet)

/**
 * One DIAG log mask set. It has at least one field set.
 *
 * @property base The name of the base mask, or null.
 * @property ssidRanges Inclusive SSID ranges. In each range `first <= last`.
 * @property ssids Single SSIDs. Unique.
 * @property logCodes Inclusive log code ranges. In each range `first <= last`.
 * @property mtraceClients The Mtrace client table, in file order. Each client appears once.
 */
data class ProfileMaskSet(
    val base: String?,
    val ssidRanges: List<SsidRange>,
    val ssids: List<SsidEntry>,
    val logCodes: List<LogCodeRange>,
    val mtraceClients: List<MtraceClientLevel> = emptyList(),
)

/** The log level mask of one Mtrace client. A level mask of 0 keeps the client silent. */
data class MtraceClientLevel(val client: Int, val levelMask: Int)

/**
 * An inclusive SSID range.
 *
 * @property levelMask The log levels to enable, or null for all levels.
 */
data class SsidRange(val first: Int, val last: Int, val levelMask: Long?)

/**
 * One SSID.
 *
 * @property levelMask The log levels to enable, or null for all levels.
 */
data class SsidEntry(val ssid: Int, val levelMask: Long?)

/** An inclusive range of DIAG log codes. */
data class LogCodeRange(val first: Int, val last: Int)

/**
 * One entry of the modem setting allow-list.
 *
 * @property path The canonical path: no `.` or `..` part, no double or trailing slash.
 * @property encoding The value encoding token.
 * @property maxBytes The largest value a write may have, 1 to 65536.
 * @property writable False makes the entry read-only. The file default is true.
 * @property applies When a change takes effect.
 * @property revert How a change is reverted.
 */
data class ProfileNvItem(
    val path: String,
    val encoding: String,
    val maxBytes: Int,
    val writable: Boolean,
    val applies: NvApplies,
    val revert: NvRevert,
)

/** When a modem setting change takes effect. */
enum class NvApplies(val jsonName: String) {
    LIVE("live"),
    ON_MODEM_RESTART("on_modem_restart"),
    UNKNOWN("unknown"),
}

/** How a modem setting change is reverted. */
enum class NvRevert(val jsonName: String) {
    RESTORE_PREV("restore_prev"),
    UNLINK_IF_ABSENT("unlink_if_absent"),
}

/**
 * One GNSS configuration file that the overlay can replace.
 *
 * Entries of one [role] are candidates in profile order: the first file that exists on the phone
 * is the target. The overlay file gets [selinuxLabel] when it is set, else the label of the
 * target file.
 *
 * @property verified True when a person verified the file. The file default is false.
 * @property role Which reader uses the file. The file default is [GpsConfRole.HAL_GPS].
 * @property selinuxLabel The SELinux label of the file, or null when the profile does not say.
 * @property applies When a change of the file takes effect. The file default is
 *   [GpsConfApplies.REBOOT].
 */
data class GpsConfFile(
    val path: String,
    val verified: Boolean,
    val role: GpsConfRole = GpsConfRole.HAL_GPS,
    val selinuxLabel: String? = null,
    val applies: GpsConfApplies = GpsConfApplies.REBOOT,
)

/** Which reader uses a GNSS configuration file. */
enum class GpsConfRole(val jsonName: String) {
    /** The main file of the chipset location service. */
    HAL_GPS("hal_gps"),

    /** The second file of the chipset location service. */
    HAL_IZAT("hal_izat"),

    /**
     * The Android GNSS debug file. Android reads it after the carrier values, so its values win.
     * Android also sends them to the location service during an emergency call.
     */
    FRAMEWORK("framework"),
}

/** When a change of a GNSS configuration file takes effect. */
enum class GpsConfApplies(val jsonName: String) {
    /** After the next phone start. */
    REBOOT("reboot"),

    /** After the location service starts again. */
    HAL_RESTART("hal_restart"),

    /** At once, the next time the reader loads the file. */
    LIVE("live"),
}

/** One value of the OEM extension data. */
sealed interface OemValue {
    /** Names mapped to unsigned 32-bit ids. */
    data class Ids(val ids: Map<String, Long>) : OemValue

    /** A list of strings. */
    data class Texts(val texts: List<String>) : OemValue
}
