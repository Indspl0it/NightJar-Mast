package dev.nightjar.mast.quality.control

/**
 * The commands of the test control provider and the caller check. Pure Kotlin, so the unit tests
 * can check every refusal without a device.
 *
 * - [DUMP]: no arg. Returns the state as JSON.
 * - [ALERTS]: no arg. Returns the alert latency samples of the performance probe.
 * - [ALERTS_RESET]: no arg. Clears the samples and trigger times of the probe.
 * - [OTA_SET]: extras [EXTRA_FINGERPRINT] and [EXTRA_EXT_BUILD_ID] (one or both). Stores the fake
 *   build values of the update tests. They apply at the next app start.
 * - [OTA_CLEAR]: no arg. Removes the fake build values.
 * - [CAPABILITIES]: no arg. The tier, the matched profile and every capability that is not
 *   available, with its reason.
 */
public object ControlCommands {
    public const val DUMP: String = "dump"
    public const val ALERTS: String = "alerts"
    public const val ALERTS_RESET: String = "alerts_reset"
    public const val OTA_SET: String = "ota_set"
    public const val OTA_CLEAR: String = "ota_clear"
    public const val CAPABILITIES: String = "capabilities"
    public const val EXTRA_FINGERPRINT: String = "fingerprint"
    public const val EXTRA_EXT_BUILD_ID: String = "extBuildId"

    /** The key of the result JSON in the returned bundle. */
    public const val RESULT_JSON: String = "json"

    /** Linux UIDs that may call the provider: root and shell. */
    public val ALLOWED_UIDS: Set<Int> = setOf(ROOT_UID, SHELL_UID)

    private const val ROOT_UID = 0
    private const val SHELL_UID = 2000

    public fun isAllowedCaller(uid: Int): Boolean = uid in ALLOWED_UIDS

    /** The JSON text that a refused or failed command returns. */
    public fun errorJson(message: String): String = ControlJson.obj(
        "ok" to false,
        "error" to message,
    )
}
