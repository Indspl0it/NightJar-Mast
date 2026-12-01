package dev.nightjar.mast.alerts.channel

/** Where channels are created. The real sink uses the system; tests use an in-memory sink. */
interface ChannelSink {
    /** Create the channel. The call must do nothing harmful when the channel already exists. */
    fun create(spec: AlertChannelSpec)
}
