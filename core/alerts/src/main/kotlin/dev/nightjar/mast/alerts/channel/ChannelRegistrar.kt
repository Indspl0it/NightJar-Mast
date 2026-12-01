package dev.nightjar.mast.alerts.channel

/**
 * Creates every channel of [AlertChannels.all]. The call is safe to repeat: the system keeps
 * an existing channel and its user settings, and ignores a second create with the same ID.
 */
class ChannelRegistrar(
    private val sink: ChannelSink,
    private val channels: List<AlertChannelSpec> = AlertChannels.all,
) {
    /** Returns the IDs that the call asked the sink to create. */
    fun registerAll(): List<String> = channels.map { spec ->
        sink.create(spec)
        spec.id
    }
}
