package dev.nightjar.mast.backend.bridgeclient.ipc

/**
 * Counters of the bridge client since it was created. For diagnostics and tests.
 *
 * @property connections Connections that reached `HelloAck`.
 * @property batchesReceived `EventBatch` frames received.
 * @property eventsDelivered Events handed on to [BridgeClient.events], gap markers included.
 * @property duplicateBatches Batches dropped because the client already had their events.
 * @property overlappingBatches Batches that started before the resume point but ended after it.
 * @property gapMarkers `MonitoringGap` markers from the bridge.
 * @property clientGapMarkers `MonitoringGap` markers that the client made, for a ring that the
 *   bridge started again.
 * @property unexplainedSkippedSeqs Ring numbers skipped without a gap marker. See [EventCursor].
 * @property droppedByBridge Events that the bridge dropped before they reached its ring.
 * @property droppedByClient Events that the client dropped: the event queue was full because the
 *   collector was slow, so its oldest batch went. The reader never waits for the collector.
 * @property ignoredFrames Frames that the client does not use, for example a newer frame type.
 * @property lateReplies Answers that came after their request stopped waiting.
 * @property unsupportedNotices Bridge notices that it does not support a frame of the client.
 * @property outboundDrops Heartbeat frames not sent because the send queue was full. Guard frames
 *   are never dropped.
 * @property cursorSaveFailures Failed writes of the resume point.
 * @property clientStalls Sessions that the bridge ended because this app read nothing for the write
 *   time limit of the bridge (an OEM freezer froze the app), as `HelloAck` of the next connection
 *   reported. Since this client was created, so since app start.
 */
data class BridgeClientStats(
    val connections: Long = 0,
    val batchesReceived: Long = 0,
    val eventsDelivered: Long = 0,
    val duplicateBatches: Long = 0,
    val overlappingBatches: Long = 0,
    val gapMarkers: Long = 0,
    val clientGapMarkers: Long = 0,
    val unexplainedSkippedSeqs: Long = 0,
    val droppedByBridge: Long = 0,
    val droppedByClient: Long = 0,
    val ignoredFrames: Long = 0,
    val lateReplies: Long = 0,
    val unsupportedNotices: Long = 0,
    val outboundDrops: Long = 0,
    val cursorSaveFailures: Long = 0,
    val clientStalls: Long = 0,
)
