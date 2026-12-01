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
 * @property ignoredFrames Frames that the client does not use, for example a newer frame type.
 * @property lateReplies Answers that came after their request stopped waiting.
 * @property unsupportedNotices Bridge notices that it does not support a frame of the client.
 * @property outboundDrops Heartbeat frames not sent because the send queue was full. Guard frames
 *   are never dropped.
 * @property cursorSaveFailures Failed writes of the resume point.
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
    val ignoredFrames: Long = 0,
    val lateReplies: Long = 0,
    val unsupportedNotices: Long = 0,
    val outboundDrops: Long = 0,
    val cursorSaveFailures: Long = 0,
)
