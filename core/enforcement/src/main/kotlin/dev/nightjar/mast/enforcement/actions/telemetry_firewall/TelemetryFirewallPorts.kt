package dev.nightjar.mast.enforcement.actions.telemetry_firewall

import dev.nightjar.mast.dal.api.plugin.TxnId

/** The telemetry rules that the bridge reports. */
sealed interface FirewallRead {
    /**
     * The rules in force.
     *
     * @property uids The app uids whose traffic the telemetry chain blocks now.
     * @property attached True when the NightJar chains are attached to the output path.
     */
    data class Rules(val uids: Set<Int>, val attached: Boolean) : FirewallRead

    /** The telemetry chain is not there and the bridge cannot make it. */
    data object NeedsModule : FirewallRead

    /** The rules cannot be read now. [reason] is a short code for logs. */
    data class Failed(val reason: String) : FirewallRead
}

/** The answer to one change of the telemetry rules. */
sealed interface FirewallChange {
    /** The bridge changed the rules and read them back. [uids] are the rules in force now. */
    data class Done(val uids: Set<Int>) : FirewallChange

    /** The bridge refused the change and changed nothing. [reason] is a short code for logs. */
    data class Refused(val reason: String) : FirewallChange

    /** The telemetry chain is not there. Nothing changed. */
    data object NeedsModule : FirewallChange

    /** The change failed or did not answer. The rules may or may not have changed. */
    data class Failed(val reason: String) : FirewallChange
}

/**
 * The telemetry firewall of the bridge: reject rules by app uid in the NightJar telemetry chain.
 * The app binds it. Without a binding the action is not supported.
 */
interface TelemetryFirewallPort {
    /** The rules in force. */
    suspend fun list(): FirewallRead

    /** Makes the rules block exactly [uids]. [uids] are app uids (app id 10000 to 19999). */
    suspend fun replace(uids: Set<Int>, txn: TxnId): FirewallChange

    /** Removes every rule that NightJar added. Never waits for a call. */
    suspend fun clear(txn: TxnId): FirewallChange
}

/**
 * The uids to block: the telemetry packages that the device profile lists, for each user that
 * has them installed. The app binds it. Without a binding there is nothing to block.
 */
fun interface TelemetryTargets {
    /**
     * The app uids of the listed packages that are installed now. An empty set means that the
     * profile lists no package or none is installed. Null when the list or the packages cannot
     * be read.
     */
    suspend fun uids(): Set<Int>?
}
