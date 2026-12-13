package dev.nightjar.mast.research.masks.data

/**
 * The presets that NightJar ships. They hold only log codes whose meaning is public and stable
 * across Qualcomm modems. They hold no F3 SSIDs: SSID numbers differ between modem builds, so the
 * profile mask sets carry them.
 */
object MaskPresets {
    /** LTE RRC over-the-air messages. */
    const val LTE_RRC_OTA: Int = 0xB0C0

    /** 5G NR RRC over-the-air messages. */
    const val NR5G_RRC_OTA: Int = 0xB821

    /** GSM RR signalling messages. */
    const val GSM_RR_SIGNALLING: Int = 0x512F

    /** GSM RR signalling messages of a phone with two SIMs: the modem logs them with this code for each SIM. */
    const val GSM_RR_SIGNALLING_DUAL_SIM: Int = 0x5B2F

    /** WCDMA RRC signalling messages. */
    const val WCDMA_RRC_SIGNALLING: Int = 0x412F

    /** UMTS NAS over-the-air messages. */
    const val UMTS_NAS_OTA: Int = 0x713A

    /** LTE NAS messages: ESM and EMM, plain and security protected, in and out. */
    val LTE_NAS: LogCodeRange = LogCodeRange(0xB0E0, 0xB0ED)

    /** 5G NAS messages: 5GMM and 5GSM. */
    val NR5G_NAS: LogCodeRange = LogCodeRange(0xB800, 0xB80B)

    fun nas(): DiagMask = DiagMask(
        name = "NAS",
        logCodes = listOf(LTE_NAS, NR5G_NAS, LogCodeRange.single(UMTS_NAS_OTA)),
    ).normalized()

    fun rrc(): DiagMask = DiagMask(
        name = "RRC",
        logCodes = listOf(LTE_RRC_OTA, NR5G_RRC_OTA, GSM_RR_SIGNALLING, GSM_RR_SIGNALLING_DUAL_SIM, WCDMA_RRC_SIGNALLING)
            .map(LogCodeRange::single),
    ).normalized()

    /** The messages that show a security change: NAS and RRC together. */
    fun security(): DiagMask = (nas() + rrc()).copy(name = "Security")

    fun builtIn(): List<MaskPreset> = listOf(
        MaskPreset("builtin:security", PresetOrigin.BUILT_IN, security()),
        MaskPreset("builtin:nas", PresetOrigin.BUILT_IN, nas()),
        MaskPreset("builtin:rrc", PresetOrigin.BUILT_IN, rrc()),
    )
}
