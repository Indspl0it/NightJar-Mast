package dev.nightjar.mast.ui.protect.home.ui

import android.content.Context
import androidx.annotation.StringRes
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.ui.protect.R

/**
 * The string of a journal failure key. The journal stores a reason key (for example
 * `readback_mismatch`), never English text. A key that has no string here, or no key, gives the
 * generic "write failed". The key itself never shows on screen.
 */
@StringRes
internal fun failureReasonRes(key: String?): Int = when (key?.trim()) {
    "readback_mismatch", "readback_differs" -> R.string.protect_fail_readback_differs
    "readback_unknown", "no_report" -> R.string.protect_fail_readback_unknown
    "read_failed" -> R.string.protect_fail_read
    "store_failed", "folder_failed" -> R.string.protect_fail_store
    "call_failed" -> R.string.protect_fail_call
    "no_root" -> R.string.protect_fail_no_root
    "no_link", "not_connected" -> R.string.protect_fail_no_link
    "hook_absent", "hook_unresolved", "hook_starting", "hook_policy" -> R.string.protect_fail_hook
    "not_available", "not_installed", "no_action", "no_source" -> R.string.protect_fail_not_available
    "no_subscription", "not_a_sim_slot" -> R.string.protect_fail_no_sim
    "no_band_left", "no_band_table", "no_other_band_known" -> R.string.protect_fail_no_band
    "no_partitions", "no_backup", "no_backup_reason" -> R.string.protect_fail_no_backup
    "modem_restores_value" -> R.string.protect_fail_modem_restores
    else -> R.string.protect_write_failed
}

/** The text of a journal failure key: "write failed", or "write failed (<cause>)" for a known key. */
internal fun failureText(context: Context, key: String?): String {
    val res = failureReasonRes(key)
    // The write held; the modem put its own value back at start. That is the whole fact, not a write failure.
    if (res == R.string.protect_fail_modem_restores) return context.getString(res)
    val generic = context.getString(R.string.protect_write_failed)
    return if (res == R.string.protect_write_failed) generic else context.getString(R.string.protect_fail_with_cause, generic, context.getString(res))
}

/** The log text of what a held change waited for. */
@StringRes
internal fun heldLogRes(reason: HeldReason?): Int = when (reason) {
    HeldReason.CALL_ACTIVE -> R.string.protect_log_held_call
    HeldReason.WAITING_FOR_HOOK -> R.string.protect_log_held_hook
    HeldReason.NEEDS_MODEM_RESTART -> R.string.protect_log_held_restart
    null -> R.string.protect_log_held
}
