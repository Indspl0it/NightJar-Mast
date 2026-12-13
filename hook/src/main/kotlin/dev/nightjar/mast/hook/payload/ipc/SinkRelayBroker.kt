package dev.nightjar.mast.hook.payload.ipc

/**
 * The decisions of the system server broker (see [SinkRelayRules]), without Android classes, so a
 * JVM test can run them with fakes. [B] is the type of the app's sink binder.
 *
 * Every step is the answer to an event. The broker keeps no timer and retries nothing:
 * - [onSinkUp]: the system server linked to the app. The sink goes to every process that asked,
 *   and to every installed hooked system package ([Ports.hookedUids]). A request can be lost: a
 *   hooked process asks once, and it can ask before the receivers of the system server exist. The
 *   hooked packages need no request, so after each app start every hooked process links again.
 * - [onSinkDown]: that link ended. Nothing is granted until the next [onSinkUp].
 * - [onRequest]: a hooked process asks once. It is remembered, and it gets the sink at once when
 *   the sink is up. After an app start it gets the sink through [onSinkUp]. A sender that is not a
 *   process of the hook scope is dropped: it is not remembered and it never gets the sink.
 * - [isAnnounceFromApp]: tells if an announce broadcast came from the app itself.
 *
 * Thread safe.
 */
internal class SinkRelayBroker<B : Any>(private val ports: Ports<B>) {
    /** What the broker needs from the system. */
    interface Ports<B : Any> {
        /** UID of the app. The system server always sees the app. Null when it is not known. */
        fun appUid(): Int?

        /** Package names of [uid], or null when the UID is not known. */
        fun packagesOf(uid: Int): Array<String>?

        /** True when [sink] still points to a live process. */
        fun isAlive(sink: B): Boolean

        /**
         * True when [pkg] is a package that the hook loads into and that is a system package. A
         * normal app never is, whatever its name: a normal app cannot take the name of a system
         * package, and an update of one needs the same signature.
         */
        fun isHookedPackage(pkg: String): Boolean

        /**
         * The UIDs of the installed packages that the hook loads into and that are system
         * packages (see [isHookedPackage]). These get the sink at each [onSinkUp], also without a
         * request. Empty when nothing is known.
         */
        fun hookedUids(): Collection<Int> = emptyList()

        /** Sends the grant of [sink] and [appUid] to [pkg], a package of the process [uid]. */
        fun grant(uid: Int, pkg: String, sink: B, appUid: Int)
    }

    private val lock = Any()
    private val interested = LinkedHashSet<Int>()
    private var sink: B? = null

    /** The number of processes that asked and wait for the sink. */
    val interestedCount: Int get() = synchronized(lock) { interested.size }

    /**
     * The system server's link to the app is up. Every process that asked gets the sink, and every
     * hooked system package gets it too. The package lookups and the grants run outside the lock.
     */
    fun onSinkUp(newSink: B) {
        val asked = synchronized(lock) {
            sink = newSink
            interested.toList()
        }
        val standing = try {
            ports.hookedUids().filter { SinkRelayRules.mayAsk(it) }
        } catch (_: Throwable) {
            // Without the lookup the processes that asked still get the sink.
            emptyList()
        }
        for (uid in (asked + standing).distinct()) grantTo(uid, newSink)
    }

    /** The system server's link to the app ended. */
    fun onSinkDown() {
        synchronized(lock) { sink = null }
    }

    /** A hooked process of [sentFromUid] asks for the sink, now and after each app start. */
    fun onRequest(sentFromUid: Int) {
        if (!SinkRelayRules.mayAsk(sentFromUid)) return
        // The sink is the hook's own channel. Only a process that the hook runs in may ask for it.
        if (hookedRecipients(sentFromUid).isEmpty()) return
        val current = synchronized(lock) {
            if (interested.size >= MAX_INTERESTED && sentFromUid !in interested) {
                // The oldest UID goes: a process that still runs asks again when it restarts.
                interested.remove(interested.first())
            }
            interested.add(sentFromUid)
            sink
        }
        if (current != null) grantTo(sentFromUid, current)
    }

    /** True when an announce that came from [sentFromUid] is from the app itself. */
    fun isAnnounceFromApp(sentFromUid: Int): Boolean {
        val uid = try {
            ports.appUid()
        } catch (_: Throwable) {
            null
        }
        return uid != null && uid == sentFromUid
    }

    /**
     * The packages of [uid] that are in the hook scope and are system packages. Empty on any error.
     * The hook scope filter comes before the cap of [SinkRelayRules.recipients]: a shared UID (the
     * system UID, the phone UID) has many packages, and the hooked one can come after the cap.
     */
    private fun hookedRecipients(uid: Int): List<String> = try {
        val hooked = ports.packagesOf(uid).orEmpty().filter { pkg ->
            pkg.isNotBlank() && pkg != SinkRelayRules.SYSTEM_PACKAGE && isHooked(pkg)
        }
        SinkRelayRules.recipients(hooked.toTypedArray())
    } catch (_: Throwable) {
        emptyList()
    }

    /** True when [pkg] is a hooked system package. A lookup that throws counts as not hooked. */
    private fun isHooked(pkg: String): Boolean = try {
        ports.isHookedPackage(pkg)
    } catch (_: Throwable) {
        false
    }

    private fun grantTo(uid: Int, sink: B) {
        try {
            if (!ports.isAlive(sink)) return
            val appUid = ports.appUid() ?: return
            for (pkg in hookedRecipients(uid)) ports.grant(uid, pkg, sink, appUid)
        } catch (_: Throwable) {
            // One failed grant never stops the grants to the others.
        }
    }

    companion object {
        /** The most processes that the broker remembers. */
        const val MAX_INTERESTED: Int = 256
    }
}
