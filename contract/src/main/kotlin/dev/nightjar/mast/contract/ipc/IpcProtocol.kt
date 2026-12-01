package dev.nightjar.mast.contract.ipc

/**
 * Sequence of the protocol between the app and the root bridge, and the rules that both sides
 * apply. The bridge implements the same rules from this description and from IpcConstants.
 *
 * Framing. Each frame is a 4-byte big-endian unsigned length, followed by one encoded Frame of
 * that length. FrameCodec reads and writes this format. A length larger than
 * IpcConstants.MAX_FRAME_BYTES (1 MiB) is a protocol error. The receiver closes the connection.
 *
 * Step 1, authentication. The app connects to the bridge Unix socket. Before the bridge reads
 * any frame, it gets the peer UID from SO_PEERCRED. It also gets the SHA-256 of the app signing
 * certificate. The bridge compares the UID with the app UID. It compares the digest with the
 * digest that is compiled into the bridge. This digest is the shared maintainer APK key. On any
 * mismatch the bridge closes the socket without reading a frame. It records AUTH_REJECT and adds
 * 1 to Health.auth_rejects.
 *
 * Step 2, hello. The first app frame must be Hello. When the first frame is not Hello, the bridge
 * sends HelloReject with reason REASON_NOT_HELLO and closes the connection. When Hello.api_level
 * is less than min_api or more than max_api of the bridge, the bridge sends HelloReject with
 * reason REASON_API_LEVEL and closes the connection. See acceptsApiLevel. Otherwise the bridge
 * sends HelloAck with its API range, a session_id that is not 0 and the ring buffer range. The
 * app sends api_level IpcConstants.IPC_API_LEVEL and an identifier_salt of exactly
 * IpcConstants.IDENTIFIER_SALT_BYTES bytes.
 *
 * Step 3, set-up. After HelloAck the app sends Configure, then Subscribe. This order is
 * mandatory. The bridge enforces the order. Before HelloAck, a first frame that is not Hello
 * gets HelloReject with reason REASON_NOT_HELLO, and the bridge closes the connection. After
 * HelloAck, a second Hello or a set-up message out of order gets Goodbye, and the bridge closes
 * the connection. *
 * Step 4, event batches. While a subscription is active, the bridge sends EventBatch at least
 * every IpcConstants.BATCH_MAX_INTERVAL_MS (50 ms). It also sends a batch when
 * IpcConstants.BATCH_MAX_EVENTS (256) events wait, if that comes first. Each batch carries
 * first_seq, last_seq and the number of dropped events.
 *
 * Step 5, catch-up after a reconnect. The app sends Subscribe with from_seq set to N, the next
 * sequence number that it needs. When the ring buffer still holds N, the bridge sends again from
 * N with no gap. When the ring buffer no longer holds N, the first event of the first batch is a
 * MonitoringGap event. There is no separate gap message on the live path.
 *
 * Step 6, writes. Only WriteRequest and RestoreAll can change modem state. The bridge answers
 * each WriteRequest with one WriteResult with the same txn_id. Its status is one of the
 * WriteResult.Status values. The bridge has no generic command execution. A Command never
 * changes modem state.
 *
 * Step 7, no call gate in the bridge. The bridge always accepts RestoreAll. The app decides
 * about a call. The bridge never refuses a WriteRequest because of a call.
 *
 * Step 8, no periodic check-in. Neither side sends Heartbeat periodically, and neither side ends
 * a quiet connection. A side that dies closes the socket, and its peer sees the end of the stream
 * at once. A side that hangs is found by the time limit of each request. Heartbeat stays in the
 * protocol as an optional message: a side may receive it from an older peer and ignores it.
 *
 * Step 9, close. Either side can send Goodbye. The sender then closes the connection.
 *
 * @since apiLevel 1
 */
public object IpcProtocol {

    /**
     * Returns true when the bridge accepts a Hello with this API level.
     *
     * @param apiLevel Hello.api_level from the app.
     * @param minApi Lowest API level that the bridge accepts.
     * @param maxApi Highest API level that the bridge accepts.
     */
    public fun acceptsApiLevel(apiLevel: Int, minApi: Int, maxApi: Int): Boolean =
        // Proto uint32 values arrive as Int. Compare them unsigned.
        apiLevel.toUInt() >= minApi.toUInt() && apiLevel.toUInt() <= maxApi.toUInt()
}
