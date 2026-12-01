package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.runtime.Immutable

/**
 * Modem message counts in one time bin.
 *
 * @property sent messages the phone sent to the network. Null when not counted: the bin draws hatched.
 * @property received messages the phone received. Null when not counted.
 */
@Immutable
data class MessageRateBin(val sent: Int?, val received: Int?) {
    init {
        require(sent == null || sent >= 0) { "A message count must not be negative" }
        require(received == null || received >= 0) { "A message count must not be negative" }
    }
}

/**
 * Data of the [MessageRateChart] on the Research screen.
 *
 * @property bins bins in time order, oldest first. The last bin is the current one and gets an outline.
 * @property binSeconds length of one bin in seconds. The design chart uses 10 s bins over 5 minutes.
 * @property total true when the source has no direction. Each bin's `sent` then holds the count of
 *   all messages and `received` is ignored. The chart draws one series, "Messages".
 */
@Immutable
data class MessageRateData(
    val bins: List<MessageRateBin>,
    val binSeconds: Int = DEFAULT_BIN_SECONDS,
    val total: Boolean = false,
) {
    init {
        require(binSeconds > 0) { "The bin length must be positive" }
    }

    companion object {
        /** Default bin length: 10 seconds. */
        const val DEFAULT_BIN_SECONDS: Int = 10
    }
}
