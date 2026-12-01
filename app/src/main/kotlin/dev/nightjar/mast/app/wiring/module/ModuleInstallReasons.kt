package dev.nightjar.mast.app.wiring.module

import androidx.annotation.StringRes
import dev.nightjar.mast.R

/**
 * Maps the code or message that a failed module install carries to a plain sentence.
 *
 * The detail of a [ModuleInstallFailure.PROVIDER] failure is a bridge code (for example
 * `did_not_run`) or the free text of the root manager. The user never sees either: a known code
 * gets its own sentence, and everything else gets one general sentence. The raw detail goes only
 * to the log, through [loggable].
 */
internal object ModuleInstallReasons {

    /** The sentence for [detail]. A blank, free-text or unknown detail gives the general sentence. */
    @StringRes
    fun providerReason(detail: String?): Int = when (detail?.trim()) {
        "bad_sha256", "staged_hash_mismatch", "invalid_staged_zip" -> R.string.module_install_failed_copy_mismatch
        "no_staged_zip" -> R.string.module_install_failed_copy_missing
        "module_not_installed" -> R.string.module_install_failed_not_installed
        "invalid_provider" -> R.string.module_install_failed_provider_unknown
        "no_txn", "no_writer_key" -> R.string.module_install_failed_bridge_not_ready
        "did_not_run" -> R.string.module_install_failed_did_not_run
        "command_failed" -> R.string.module_install_failed_command_failed
        "timeout" -> R.string.module_install_failed_timeout
        else -> R.string.module_install_failed_provider
    }

    /**
     * The text that may go to the log for [detail]. A bridge code is a short word with lower case
     * letters, digits and underscores, and it is logged as it is. Free text from the root manager
     * is logged as its length only, so no path or name from it reaches the log.
     */
    fun loggable(detail: String?): String {
        val text = detail?.trim().orEmpty()
        return when {
            text.isEmpty() -> "none"
            CODE.matches(text) -> text
            else -> "free text of ${text.length} characters"
        }
    }

    private val CODE = Regex("[a-z0-9_]{1,48}")
}
