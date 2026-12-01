package dev.nightjar.mast.alerts.system

/**
 * Notification IDs and pending-intent request codes of system notices.
 *
 * System notices are posted with the tag [TAG]. Android keeps tagged and untagged notifications
 * apart, so an incident notification (untagged, ID from the incident row) never collides with a
 * system notice. The IDs are also negative and in a fixed range per notice type, so they stay apart
 * even if a later change drops the tag.
 *
 * Each type has a range of [RANGE] IDs. Types with many instances (export per export
 * ID) map the instance into that range with a floor modulo, so the same
 * instance always gets the same ID.
 */
object NoticeIds {
    /** The tag of every system notice. */
    const val TAG: String = "nj_system"

    /** The number of IDs per notice type. */
    const val RANGE: Int = 1_000_000

    // The top of the system range.
    private const val TOP: Int = -100_000_000
    private const val TYPES: Int = 7

    /** The lowest ID that a system notice can have. */
    const val LOWEST_ID: Int = TOP - TYPES * RANGE + 1

    /** The highest ID that a system notice can have. */
    const val HIGHEST_ID: Int = TOP

    // Request codes of incident notifications use 0 up to 800 million. System codes start at
    // 1 billion. Each type has TYPE_CODES codes: ACTIONS codes for each of RANGE instances.
    // The highest code is 1 billion + 6 * 140 million + 4 million, below Int.MAX_VALUE.
    private const val REQUEST_BASE: Int = 1_000_000_000
    private const val TYPE_CODES: Int = 140_000_000
    private const val ACTIONS: Int = 4

    /** The notification ID of [key]. Always in [LOWEST_ID]..[HIGHEST_ID]. */
    fun notificationId(key: NoticeKey): Int = TOP - typeIndex(key) * RANGE - instance(key)

    /**
     * The request code for [action] of [key]. Different keys or actions give different codes while
     * their instances differ in the range. Always at or above 1 billion.
     */
    fun requestCode(key: NoticeKey, action: NoticeAction): Int =
        REQUEST_BASE + typeIndex(key) * TYPE_CODES + instance(key) * ACTIONS + action.code

    private fun typeIndex(key: NoticeKey): Int = when (key) {
        NoticeKey.Lockdown -> 0
        is NoticeKey.ChangeFailed -> 1
        NoticeKey.Monitoring -> 3
        NoticeKey.Health -> 4
        is NoticeKey.Research -> 5
        is NoticeKey.Export -> 6
    }

    // Always in 0 until RANGE. A transaction ID is an unsigned number (see TxnId.toText), so it
    // takes the unsigned remainder: a signed one would put 2^64 - 1 on the same ID as 999 999.
    private fun instance(key: NoticeKey): Int = when (key) {
        is NoticeKey.Export -> Math.floorMod(key.exportId, RANGE.toLong()).toInt()
        is NoticeKey.Research -> key.kind.ordinal
        // At most (FEATURE_BUCKETS - 1) * 9 + 8 = 899 999, inside the range. Two features in the same
        // bucket share one notice per slot; the feature IDs of the catalog all differ in their bucket.
        is NoticeKey.ChangeFailed ->
            Math.floorMod(key.featureId.hashCode(), FEATURE_BUCKETS) * (NoticeKey.ChangeFailed.ALL_SLOT + 1) + key.slot
        NoticeKey.Lockdown, NoticeKey.Monitoring, NoticeKey.Health -> 0
    }

    private const val FEATURE_BUCKETS: Int = 100_000
}

/** The tap or button that a pending intent of a system notice stands for. The code never changes. */
enum class NoticeAction(val code: Int) {
    /** The tap on the notification body. */
    OPEN(0),

    /** The "Restore" button of the lockdown notice. */
    RESTORE(1),

    /** The "Open Protect" button of the change failed notice. */
    OPEN_PROTECT(2),
}
