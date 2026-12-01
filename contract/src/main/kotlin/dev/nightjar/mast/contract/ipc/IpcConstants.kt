package dev.nightjar.mast.contract.ipc

/**
 * Fixed numbers of the protocol between the app and the root bridge.
 *
 * The app and the bridge both use these values. The bridge copies them into its own constants.
 * A change to a value is a protocol change and needs a new IPC_API_LEVEL.
 *
 * See IpcProtocol for the connection sequence that uses these values.
 *
 * @since apiLevel 1
 */
public object IpcConstants {
    /** Protocol API level that this contract defines. The app sends it in Hello.api_level. */
    public const val IPC_API_LEVEL: Int = 1

    /** Size of the length prefix in front of each frame: an unsigned 32-bit big-endian integer. */
    public const val FRAME_LENGTH_PREFIX_BYTES: Int = 4

    /**
     * Largest permitted encoded Frame, in bytes (1 MiB). The length prefix is not included.
     *
     * A frame larger than this value is a protocol error. The receiver closes the connection.
     */
    public const val MAX_FRAME_BYTES: Int = 1_048_576

    /** Longest time between two EventBatch frames of one subscription, in milliseconds. */
    public const val BATCH_MAX_INTERVAL_MS: Long = 50L

    /** Largest number of events in one EventBatch. When this many events wait, the bridge sends. */
    public const val BATCH_MAX_EVENTS: Int = 256

    /** Exact length of Hello.identifier_salt, in bytes. */
    public const val IDENTIFIER_SALT_BYTES: Int = 32
}
