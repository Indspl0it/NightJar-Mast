package dev.nightjar.mast.hook.host

/**
 * Package facts that the app-side caller check needs. The Android implementation asks the app's
 * PackageManager. Every method returns null when the fact is unknown, and never throws.
 */
internal interface PeerIdentity {
    /** Packages that run with [uid], or null when unknown. */
    fun packagesForUid(uid: Int): List<String>?

    /** SHA-256 digests (lower-case hex) of the current signing certificates of [packageName]. */
    fun certDigests(packageName: String): Set<String>?

    /**
     * True when [packageName] is a system package (preinstalled on a read-only partition, or a
     * validly signed update of one), false when not, null when unknown.
     */
    fun isSystemPackage(packageName: String): Boolean? = null
}

/**
 * The IHookControl endpoint of one hooked process, as the app sees it. The Android implementation
 * wraps the binder proxy. Every call is one-way and returns false when it did not reach the
 * process. No method throws.
 */
internal interface ControlEndpoint {
    /** Calls [onDeath] once when the hooked process dies. Returns false when it is already dead. */
    fun linkToDeath(onDeath: () -> Unit): Boolean

    /** Removes the death link. Safe to call more than once. */
    fun unlinkToDeath()

    /** True when this endpoint and [other] are the same binder object. */
    fun sameAs(other: ControlEndpoint): Boolean

    fun setKillSwitches(allOff: Boolean, offHookIds: List<String>): Boolean

    fun setPolicySnapshot(snapshot: ByteArray): Boolean

    fun release(confirmId: Long, allow: Boolean): Boolean

    /** IHookControl.runCommand(). The answer comes back in IHookSink.onCommandResult(). */
    fun runCommand(requestId: Long, kind: Int, payload: ByteArray): Boolean
}

/** Fixed limits of the app side of the hook channel. */
internal object HostLimits {
    /** Same value as IHookSink.PROTOCOL_VERSION. A JVM test checks that the two stay equal. */
    const val PROTOCOL_VERSION: Int = 1

    /** Same value as IHookSink.REGISTER_REJECTED. */
    const val REGISTER_REJECTED: Int = -1

    /** Most hook ids in a manifest or a kill-switch list. */
    const val MAX_HOOK_IDS: Int = 256

    /** Longest process name that the app accepts. */
    const val MAX_PROCESS_NAME_CHARS: Int = 128

    /** Largest encoded event that the app decodes. Same limit as the hook side. */
    const val MAX_EVENT_BYTES: Int = 64 * 1024

    /** Largest confirmation details that the app accepts. */
    const val MAX_CONFIRM_DETAILS_BYTES: Int = 64 * 1024

    /** Largest encoded policy snapshot. Same limit as the hook side. */
    const val MAX_SNAPSHOT_BYTES: Int = 256 * 1024

    /** Most hook entries in one policy snapshot. */
    const val MAX_POLICY_HOOKS: Int = 256

    /** Largest command payload. Same limit as the hook side. */
    const val MAX_COMMAND_PAYLOAD_BYTES: Int = 64 * 1024

    /** Largest command result that the app accepts. Same limit as the hook side. */
    const val MAX_COMMAND_RESULT_BYTES: Int = 64 * 1024

    /** Most commands that wait for an answer at one time, over all hooked processes. */
    const val MAX_PENDING_COMMANDS: Int = 64

    /** Time limit of a command when the caller gives none. */
    const val COMMAND_TIMEOUT_MS: Long = 5_000L

    /** Longest time limit of a command. */
    const val MAX_COMMAND_TIMEOUT_MS: Long = 60_000L

    /** How long a positive caller check stays valid for one-way calls from a registered UID. */
    const val TRUST_CACHE_NANOS: Long = 30_000_000_000L

    /** A hook id: a lowercase letter, then at most 63 lowercase letters, digits or underscores. */
    val HOOK_ID: Regex = Regex("[a-z][a-z0-9_]{0,63}")

    /** A process name: letters, digits and the characters `.`, `_`, `:` and `-`. */
    val PROCESS_NAME: Regex = Regex("[A-Za-z0-9._:-]{1,$MAX_PROCESS_NAME_CHARS}")
}
