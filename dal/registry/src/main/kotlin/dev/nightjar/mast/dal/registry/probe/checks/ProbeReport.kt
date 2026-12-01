package dev.nightjar.mast.dal.registry.probe.checks

import dev.nightjar.mast.dal.api.model.QdbStatus

/** One check of the capability probe. [key] is the stable name in the stored report. */
enum class ProbeCheck(val key: String) {
    /** The root grant (`su`). */
    ROOT("root"),

    /** The chipset maker and platform from the system properties. */
    CHIPSET("chipset"),

    /** The QRTR service map: the DIAG, QMI and profile services. */
    QRTR_SERVICES("qrtr_services"),

    /** The DIAG command port answers a version request. */
    DIAG("diag"),

    /** The extended modem build identifier. */
    EXT_BUILD_ID("ext_build_id"),

    /** Whether the modem log shows radio and network messages in plain text. */
    OTA_LOG_MODE("ota_log_mode"),

    /** The modem message database is available and matches the modem build. */
    QDB("qdb"),

    /** The Android radio interface version and its security API results. */
    RADIO_INTERFACE("radio_interface"),

    /** The device-family extension: hook loaded and key log handler resolved. */
    OEM_EXTENSION("oem_extension"),

    /** A metadata read of a modem file that the profile knows. */
    EFS_READ("efs_read"),

    /** The guarded writer answers and the profile allows at least one write. No write is sent. */
    EFS_WRITE_READY("efs_write_ready"),

    /** The number of SIM slots and present SIMs. */
    SIM_COUNT("sim_count"),

    /** Install level 2: the boot module service is present. */
    INSTALL_L2("install_l2"),

    /** Install level 3: the hook sends heartbeats. */
    INSTALL_L3("install_l3"),
    ;

    companion object {
        /** The check for [key], or null for an unknown key. */
        fun fromKey(key: String): ProbeCheck? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The result of one check. A check that fails, times out or gets no answer is [UNKNOWN], never
 * [SUPPORTED].
 */
enum class CheckStatus(val key: String) {
    /** The probe confirmed that the item works. */
    SUPPORTED("supported"),

    /** The probe confirmed that a part of the item works. */
    PARTIAL("partial"),

    /** The probe confirmed that the item does not work or is not present. */
    NOT_SUPPORTED("not_supported"),

    /** The probe could not tell. Consumers treat it as not working. */
    UNKNOWN("unknown"),
    ;

    companion object {
        /** The status for [key], or null for an unknown key. */
        fun fromKey(key: String): CheckStatus? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The over-the-air log mode of the modem.
 *
 * [UNKNOWN] is treated as [ENCRYPTED] (see [effective]) and is checked again in the background.
 */
enum class OtaLogMode(val key: String) {
    /** Radio and network messages appear in plain text in the modem log. */
    PLAINTEXT("plaintext"),

    /** Radio and network messages appear only inside encrypted containers. */
    ENCRYPTED("encrypted"),

    /** The probe saw neither. */
    UNKNOWN("unknown"),
    ;

    /** The mode that consumers use: [UNKNOWN] counts as [ENCRYPTED]. */
    val effective: OtaLogMode
        get() = if (this == UNKNOWN) ENCRYPTED else this

    companion object {
        /** The mode for [key], or null for an unknown key. */
        fun fromKey(key: String): OtaLogMode? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The result of one check with its evidence.
 *
 * @property check The check.
 * @property status The result.
 * @property evidence A short technical text that tells how the probe got the result. It never
 *   contains an identifier (see [Evidence.clean]).
 * @property elapsedMs The time the check took, in milliseconds.
 */
data class CheckResult(val check: ProbeCheck, val status: CheckStatus, val evidence: String, val elapsedMs: Long) {
    init {
        require(elapsedMs >= 0) { "elapsedMs must not be negative: $elapsedMs" }
        require(evidence.length <= Evidence.MAX_CHARS) { "evidence is longer than ${Evidence.MAX_CHARS} chars" }
    }
}

/**
 * The values that the checks read. A null value means the probe could not read it.
 *
 * @property profileId The matched device profile, or null when no profile matched.
 * @property socManufacturer The chipset maker from `ro.soc.manufacturer`.
 * @property boardPlatform The platform from `ro.board.platform`.
 * @property qrtrFound The expected QRTR services that the lookup listed, in ascending order.
 * @property qrtrMissing The expected QRTR services that the lookup did not list, in ascending order.
 * @property extBuildId The extended modem build identifier.
 * @property otaLogMode The over-the-air log mode.
 * @property qdbStatus The state of the modem message database.
 * @property radioInterfaceVersion The Android radio interface version.
 * @property radioApis The result of each radio interface security API, keyed by API name.
 * @property simSlots The number of SIM slots.
 * @property simPresent The number of slots with a SIM or an active eSIM profile.
 */
data class ProbeFacts(
    val profileId: String? = null,
    val socManufacturer: String? = null,
    val boardPlatform: String? = null,
    val qrtrFound: List<Long> = emptyList(),
    val qrtrMissing: List<Long> = emptyList(),
    val extBuildId: String? = null,
    val otaLogMode: OtaLogMode = OtaLogMode.UNKNOWN,
    val qdbStatus: QdbStatus? = null,
    val radioInterfaceVersion: String? = null,
    val radioApis: Map<String, ApiResult> = emptyMap(),
    val simSlots: Int? = null,
    val simPresent: Int? = null,
) {
    init {
        require(simSlots == null || simSlots >= 0) { "simSlots must not be negative" }
        require(simPresent == null || (simPresent >= 0 && (simSlots == null || simPresent <= simSlots))) {
            "simPresent must be 0 to simSlots"
        }
        require(qrtrFound.size <= MAX_QRTR_SERVICES && qrtrMissing.size <= MAX_QRTR_SERVICES) {
            "Too many QRTR services"
        }
        require(radioApis.size <= MAX_RADIO_APIS) { "Too many radio interface APIs" }
    }

    companion object {
        /** The most expected QRTR services that a report lists. */
        const val MAX_QRTR_SERVICES: Int = 64

        /** The most radio interface APIs that a report lists. */
        const val MAX_RADIO_APIS: Int = 32
    }
}

/**
 * What NightJar cannot see on this phone. The Health screen, the compatibility matrix and the
 * porting kit show these honest limits. [key] is the stable name in the stored report and the
 * suffix of the string resource key.
 */
enum class ProbeLimit(val key: String) {
    /** NightJar cannot see what the network does with the data it gets. Always present. */
    NETWORK_SIDE("network_side"),

    /** NightJar cannot see inside the SIM card programs. Always present. */
    SIM_INTERNALS("sim_internals"),

    /** No root grant: no modem data at all. */
    NO_ROOT("no_root"),

    /** The chipset is not one that the modem backends support. */
    UNSUPPORTED_CHIPSET("unsupported_chipset"),

    /** Some expected modem services are not listed. */
    MODEM_SERVICES_MISSING("modem_services_missing"),

    /** The DIAG command port does not answer: no modem log. */
    NO_DIAG("no_diag"),

    /** Radio and network messages in the modem log are encrypted or not seen. */
    ENCRYPTED_RADIO_LOGS("encrypted_radio_logs"),

    /** No matching modem message database: modem debug strings cannot be decoded. */
    NO_MESSAGE_DATABASE("no_message_database"),

    /** The Android radio interface security events do not all work. */
    RADIO_INTERFACE_LIMITED("radio_interface_limited"),

    /** No device-family extension. */
    NO_OEM_EXTENSION("no_oem_extension"),

    /** Modem files cannot be read. */
    NO_MODEM_FILES("no_modem_files"),

    /** Protective modem setting changes are not available. */
    NO_PROTECTIVE_WRITES("no_protective_writes"),

    /** The SIM slots cannot be read. */
    NO_SIM_STATE("no_sim_state"),

    /** No boot module. */
    NO_BOOT_MODULE("no_boot_module"),

    /** No hook. */
    NO_HOOK("no_hook"),

    /** One or more checks could not tell. */
    UNVERIFIED_CHECKS("unverified_checks"),
    ;

    companion object {
        /** The limit for [key], or null for an unknown key. */
        fun fromKey(key: String): ProbeLimit? = entries.firstOrNull { it.key == key }

        /** The limits that every phone has. */
        val ALWAYS: List<ProbeLimit> = listOf(NETWORK_SIDE, SIM_INTERNALS)

        /** The limit that each check adds when its status is not [CheckStatus.SUPPORTED]. */
        private val BY_CHECK: Map<ProbeCheck, ProbeLimit> = mapOf(
            ProbeCheck.ROOT to NO_ROOT,
            ProbeCheck.CHIPSET to UNSUPPORTED_CHIPSET,
            ProbeCheck.QRTR_SERVICES to MODEM_SERVICES_MISSING,
            ProbeCheck.DIAG to NO_DIAG,
            ProbeCheck.OTA_LOG_MODE to ENCRYPTED_RADIO_LOGS,
            ProbeCheck.QDB to NO_MESSAGE_DATABASE,
            ProbeCheck.RADIO_INTERFACE to RADIO_INTERFACE_LIMITED,
            ProbeCheck.OEM_EXTENSION to NO_OEM_EXTENSION,
            ProbeCheck.EFS_READ to NO_MODEM_FILES,
            ProbeCheck.EFS_WRITE_READY to NO_PROTECTIVE_WRITES,
            ProbeCheck.SIM_COUNT to NO_SIM_STATE,
            ProbeCheck.INSTALL_L2 to NO_BOOT_MODULE,
            ProbeCheck.INSTALL_L3 to NO_HOOK,
        )

        /**
         * The limits for [checks]: [ALWAYS], one limit for each check that is not fully supported,
         * and [UNVERIFIED_CHECKS] when a check is unknown. The order follows the enum order.
         */
        fun from(checks: List<CheckResult>): List<ProbeLimit> {
            val found = ALWAYS.toMutableSet()
            for (result in checks) {
                if (result.status != CheckStatus.SUPPORTED) BY_CHECK[result.check]?.let(found::add)
                if (result.status == CheckStatus.UNKNOWN) found.add(UNVERIFIED_CHECKS)
            }
            return entries.filter { it in found }
        }
    }
}

/**
 * The result of one probe run. The registry, the Health screen, the compatibility matrix and the
 * porting kit read it. It holds no identifier: evidence and values pass [Evidence.clean].
 *
 * @property startedAtMs The wall-clock start of the probe, in milliseconds.
 * @property durationMs The time the probe took, in milliseconds.
 * @property checks One result for each [ProbeCheck], in enum order.
 * @property facts The values that the checks read.
 * @property limits What NightJar cannot see on this phone.
 * @property commandsSent The names of the modem commands that the probe sent, in order. At most
 *   [MAX_COMMANDS].
 * @property commandsDropped The commands that the probe sent after [commandsSent] was full.
 * @property commandsRefused The commands that the probe stopped because they are not read-only.
 *   It is 0 unless the probe has a defect.
 */
data class ProbeReport(
    val startedAtMs: Long,
    val durationMs: Long,
    val checks: List<CheckResult>,
    val facts: ProbeFacts,
    val limits: List<ProbeLimit>,
    val commandsSent: List<String>,
    val commandsDropped: Int = 0,
    val commandsRefused: Int = 0,
) {
    init {
        require(durationMs >= 0) { "durationMs must not be negative: $durationMs" }
        require(checks.map { it.check } == ProbeCheck.entries) {
            "A report has one result for each check, in enum order"
        }
        require(limits.distinct() == limits) { "Limits must be unique" }
        require(commandsSent.size <= MAX_COMMANDS) { "commandsSent holds at most $MAX_COMMANDS names" }
        require(commandsDropped >= 0 && commandsRefused >= 0) { "Counts must not be negative" }
    }

    /** The result of [check]. */
    fun result(check: ProbeCheck): CheckResult = checks[check.ordinal]

    /** The status of [check]. */
    fun status(check: ProbeCheck): CheckStatus = result(check).status

    companion object {
        /** The most command names that a report keeps. */
        const val MAX_COMMANDS: Int = 64
    }
}
