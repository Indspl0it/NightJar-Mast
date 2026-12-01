package dev.nightjar.mast.bridge.watchdog

/**
 * The fixed limits of the app-side bridge supervisor.
 *
 * A closed socket means that the bridge is down: a bridge that dies closes its socket. There is
 * no heartbeat. A lost bridge gives one restart attempt at once. The next attempt waits for an
 * event (see [BridgeSupervisor.onTrigger]). There is no retry delay and no backoff. The only
 * timer is a deadline of a known time: the wait for a connection after a start. No timer runs
 * while the bridge runs.
 */
public object WatchdogPolicy {
    /** The shortest wait of the supervisor timer. Below 1 s, so a timeout shows within 1 s. */
    public const val TICK_MS: Long = 500L

    /**
     * After a start or a reconnect request, the connection must come up in this time. This is a
     * request timeout, not a retry timer: a failed attempt is reported and waits for an event.
     */
    public const val CONNECT_WAIT_MS: Long = 15_000L
}
