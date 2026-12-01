package dev.nightjar.mast.hook.payload.ipc

/**
 * One accepted event: its channel sequence number and its encoded NormalizedEvent bytes.
 *
 * [urgent] marks an event that goes ahead of the other events. [attempted]
 * marks an event that the channel tried to send and put back. The buffer changes [channelSeq]
 * only under its lock, and only for events that the channel has not taken out yet.
 */
internal class PendingEvent(
    channelSeq: Long,
    val bytes: ByteArray,
    val urgent: Boolean = false,
) {
    @Volatile
    var channelSeq: Long = channelSeq
        internal set

    @Volatile
    var attempted: Boolean = false
        internal set
}

/**
 * Events that wait for the app, oldest first. At most [capacity] events and at most [maxBytes]
 * encoded bytes stay. When a new event does not fit, the oldest events go until it fits, and the
 * drop counter grows by one for each. Thread safe: producers add from hooked threads and the
 * channel thread takes events out.
 *
 * [offer] gives each event its channel sequence number under the same lock that adds it, so the
 * sequence numbers in the buffer always increase from oldest to newest, also with many producers.
 *
 * The channel thread takes the oldest event out with [poll] before it sends it. When the send
 * fails, [requeueFirst] puts it back in front, so the order stays the same after a reconnect.
 *
 * Urgent events (see [offerUrgent]):
 * - An urgent event goes in front of every waiting event, except events that the channel already
 *   tried to send and earlier urgent events. Urgent events keep their own order.
 * - It takes the sequence number of the event at its place, and the events behind it move up by
 *   one. So the numbers still increase in send order, and the app, which ignores a number that is
 *   not above the last one, never loses an event because of the jump.
 * - When the buffer is full, the oldest event that is not urgent goes first, for urgent and for
 *   normal events. An urgent event never makes another urgent event go. When only urgent events
 *   wait and there is no room, the new event is the one dropped and counted.
 */
internal class EventBuffer(
    private val capacity: Int,
    private val maxBytes: Long = HookIpc.MAX_BUFFER_BYTES,
) {
    private val lock = Any()
    private val events = ArrayDeque<PendingEvent>()
    private var bytesHeld = 0L
    private var nextSeq = 1L
    private var dropped = 0L

    init {
        require(capacity > 0) { "capacity must be positive" }
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    /**
     * Adds [bytes] at the end with the next channel sequence number. Returns false when an event
     * was dropped: older events that are not urgent to make room, or [bytes] itself when it alone
     * is larger than [maxBytes] or only urgent events could make room. A dropped new event gets no
     * sequence number.
     */
    fun offer(bytes: ByteArray): Boolean = synchronized(lock) {
        val size = bytes.size.toLong()
        if (size > maxBytes || !makeRoom(size)) {
            countDrop()
            return@synchronized false
        }
        val droppedAny = lastRoomDropped
        events.addLast(PendingEvent(nextSeq, bytes))
        bytesHeld += size
        advanceSeq()
        !droppedAny
    }

    /**
     * Adds an urgent event in front of the waiting events (see the class rules). Returns false
     * when an event was dropped: older events that are not urgent to make room, or [bytes] itself
     * when it alone is larger than [maxBytes] or only urgent events wait in a full buffer.
     */
    fun offerUrgent(bytes: ByteArray): Boolean = synchronized(lock) {
        val size = bytes.size.toLong()
        if (size > maxBytes || !makeRoom(size)) {
            countDrop()
            return@synchronized false
        }
        val droppedAny = lastRoomDropped
        // Behind the events already tried and behind earlier urgent events.
        var index = 0
        while (index < events.size && (events[index].attempted || events[index].urgent)) index++
        val seq = if (index < events.size) events[index].channelSeq else nextSeq
        for (i in index until events.size) {
            val event = events[i]
            if (event.channelSeq < Long.MAX_VALUE) event.channelSeq = event.channelSeq + 1
        }
        events.add(index, PendingEvent(seq, bytes, urgent = true))
        bytesHeld += size
        advanceSeq()
        !droppedAny
    }

    /** Takes the oldest event out, or returns null when the buffer is empty. */
    fun poll(): PendingEvent? = synchronized(lock) { removeAt(0) }

    /**
     * Puts an event that could not be sent back in front. When new events filled the buffer in the
     * meantime (by count or by bytes), [event] is the oldest one, so it is the one that is dropped
     * and counted. An urgent event is kept instead: the oldest events that are not urgent make
     * room, and it is dropped only when they cannot.
     */
    fun requeueFirst(event: PendingEvent) = synchronized(lock) {
        val size = event.bytes.size.toLong()
        val fits = events.size < capacity && bytesHeld + size <= maxBytes
        if (!fits && !(event.urgent && size <= maxBytes && makeRoom(size))) {
            countDrop()
        } else {
            event.attempted = true
            events.addFirst(event)
            bytesHeld += size
        }
    }

    val size: Int get() = synchronized(lock) { events.size }

    /** Encoded bytes of the events that wait. */
    val byteCount: Long get() = synchronized(lock) { bytesHeld }

    /** Events dropped since the process started. It never wraps. */
    val droppedTotal: Long get() = synchronized(lock) { dropped }

    // True when the last makeRoom call dropped an event. Read only under the lock.
    private var lastRoomDropped = false

    /**
     * Drops the oldest events that are not urgent until one more event of [size] bytes fits.
     * Returns false, and drops nothing more, when only urgent events are left and it still does
     * not fit. Callers hold the lock.
     */
    private fun makeRoom(size: Long): Boolean {
        lastRoomDropped = false
        while (events.size >= capacity || bytesHeld + size > maxBytes) {
            val index = events.indexOfFirst { !it.urgent }
            if (index < 0) return false
            removeAt(index)
            countDrop()
            lastRoomDropped = true
        }
        return true
    }

    private fun removeAt(index: Int): PendingEvent? {
        if (index !in events.indices) return null
        val event = events.removeAt(index)
        bytesHeld = maxOf(0L, bytesHeld - event.bytes.size)
        return event
    }

    private fun advanceSeq() {
        if (nextSeq < Long.MAX_VALUE) nextSeq++
    }

    private fun countDrop() {
        if (dropped < Long.MAX_VALUE) dropped++
    }
}
