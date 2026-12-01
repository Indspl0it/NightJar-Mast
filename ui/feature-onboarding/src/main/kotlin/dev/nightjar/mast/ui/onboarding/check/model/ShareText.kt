package dev.nightjar.mast.ui.onboarding.check.model

/**
 * The words of the shared device report. The screen fills them from its string resources, so the
 * builder stays free of Android.
 *
 * @property available the word for an available feature, for example "Available".
 * @property notAvailable the words for a feature that is not available, for example "Not
 *   available".
 * @property notChecked the line when the probe has no result.
 * @property tierLabel the footer label before the tier code, for example "Tier".
 */
data class ShareWords(
    val phone: String,
    val build: String,
    val dataSource: String,
    val available: String,
    val notAvailable: String,
    val notChecked: String,
    val tierLabel: String,
)

/** Builds the plain text that the Share button sends. */
object ShareText {

    /**
     * The report: phone model, build, the tier in plain words, then one line per feature, and the
     * tier code only in the footer.
     */
    fun build(state: DeviceCheckUiState, words: ShareWords): String = buildString {
        appendLine("${words.phone}: ${state.device.phoneName}")
        appendLine("${words.build}: ${state.device.build}")
        state.tierDescription?.takeIf { it.isNotBlank() }?.let { appendLine("${words.dataSource}: $it") }
        appendLine()
        if (state.features.isEmpty()) {
            appendLine(words.notChecked)
        } else {
            state.features.sortedBy { it.title }.forEach { feature ->
                val line = when {
                    feature.available -> words.available
                    feature.reason.isNullOrBlank() -> words.notAvailable
                    else -> "${words.notAvailable} — ${feature.reason}"
                }
                appendLine("${feature.title}: $line")
            }
        }
        state.tier?.let {
            appendLine()
            append("${words.tierLabel}: ${it.name}")
        }
    }.trimEnd()
}
