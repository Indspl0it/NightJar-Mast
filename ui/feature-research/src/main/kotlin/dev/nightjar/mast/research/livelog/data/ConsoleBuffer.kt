package dev.nightjar.mast.research.livelog.data

/**
 * The last [capacity] console lines and the lines of the current filter.
 *
 * Adding a line costs one filter test. Changing the filter tests every stored line once. All
 * methods are thread safe.
 */
class ConsoleBuffer(
    val capacity: Int = DEFAULT_CAPACITY,
    private val compile: (ConsoleFilter) -> CompiledFilter = { CompiledFilter(it) },
) {
    init {
        require(capacity > 0) { "The capacity must be more than 0." }
    }

    private val all = ArrayDeque<ConsoleLine>()
    private val visible = ArrayDeque<ConsoleLine>()
    private var compiled: CompiledFilter = compile(ConsoleFilter())
    private var nextId = 0L
    private var version = 0L

    /** The number of stored lines. */
    val size: Int get() = synchronized(this) { all.size }

    /** Grows by one on each change, so that a reader can skip an unchanged buffer. */
    val changes: Long get() = synchronized(this) { version }

    /** Why the regex part of the filter is off, or null. */
    val regexProblem: RegexProblem? get() = synchronized(this) { compiled.regexProblem }

    /** Adds [raw] with the next ID. The oldest line goes when the buffer is full. */
    fun add(raw: RawConsoleLine): ConsoleLine = synchronized(this) {
        val line = ConsoleLine(nextId++, raw.atMs, raw.sim, raw.source, raw.text, raw.logCode, raw.ssid)
        all.addLast(line)
        if (all.size > capacity) {
            val gone = all.removeFirst()
            if (visible.firstOrNull()?.id == gone.id) visible.removeFirst()
        }
        if (compiled.matches(line)) visible.addLast(line)
        version++
        line
    }

    /** Sets the filter and tests every stored line against it. */
    fun setFilter(filter: ConsoleFilter) = synchronized(this) {
        if (filter == compiled.filter) return@synchronized
        compiled = compile(filter)
        visible.clear()
        all.forEach { if (compiled.matches(it)) visible.addLast(it) }
        version++
    }

    /** The lines of the current filter, oldest first. */
    fun visibleLines(): List<ConsoleLine> = synchronized(this) { visible.toList() }

    /** Every stored line from [fromMs], oldest first. */
    fun since(fromMs: Long): List<ConsoleLine> = synchronized(this) { all.filter { it.atMs >= fromMs } }

    fun clear() = synchronized(this) {
        all.clear()
        visible.clear()
        version++
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 10_000
    }
}
