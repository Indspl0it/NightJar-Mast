package dev.nightjar.mast.dal.api.capability

/**
 * String resource keys for [Availability.reasonKey]. The default English text is in
 * `capability-strings.properties` on the classpath of this module.
 *
 * @since apiLevel 1
 */
public object CapabilityReasons {
    /** @since apiLevel 1 */
    public const val NEEDS_ROOT: String = "cap_reason_needs_root"

    /** @since apiLevel 1 */
    public const val NEEDS_BOOT_MODULE: String = "cap_reason_needs_boot_module"

    /** @since apiLevel 1 */
    public const val NEEDS_LSPOSED: String = "cap_reason_needs_lsposed"

    /** @since apiLevel 1 */
    public const val T2_ONLY: String = "cap_reason_t2_only"

    /** @since apiLevel 1 */
    public const val QDB_MISMATCH: String = "cap_reason_qdb_mismatch"

    /** @since apiLevel 1 */
    public const val NOT_PROBED: String = "cap_reason_not_probed"

    /** @since apiLevel 1 */
    public const val FUTURE_STANDARD: String = "cap_reason_future_standard"

    /** @since apiLevel 1 */
    public const val UNVERIFIED: String = "cap_reason_unverified"

    /** @since apiLevel 1 */
    public const val OEM_ABSENT: String = "cap_reason_oem_absent"

    /**
     * The bridge does not accept the protocol API level of the app, or the app does not accept
     * the level of the bridge. Every capability that only the bridge supplies is unavailable with
     * this reason until the app and the bridge have matching versions.
     *
     * @since apiLevel 1
     */
    public const val BRIDGE_API_MISMATCH: String = "cap_reason_bridge_api_mismatch"

    /**
     * Every reason key, in declaration order.
     *
     * @since apiLevel 1
     */
    public val all: List<String> = listOf(
        // Since apiLevel 1.
        NEEDS_ROOT,
        // Since apiLevel 1.
        NEEDS_BOOT_MODULE,
        // Since apiLevel 1.
        NEEDS_LSPOSED,
        // Since apiLevel 1.
        T2_ONLY,
        // Since apiLevel 1.
        QDB_MISMATCH,
        // Since apiLevel 1.
        NOT_PROBED,
        // Since apiLevel 1.
        FUTURE_STANDARD,
        // Since apiLevel 1.
        UNVERIFIED,
        // Since apiLevel 1.
        OEM_ABSENT,
        // Since apiLevel 1.
        BRIDGE_API_MISMATCH,
    )

    /**
     * The reason key for a capability that needs [level] which is not installed yet.
     *
     * @since apiLevel 1
     */
    public fun forMissingLevel(level: InstallLevel): String = when (level) {
        InstallLevel.L1 -> NEEDS_ROOT
        InstallLevel.L2 -> NEEDS_BOOT_MODULE
        InstallLevel.L3 -> NEEDS_LSPOSED
    }
}
