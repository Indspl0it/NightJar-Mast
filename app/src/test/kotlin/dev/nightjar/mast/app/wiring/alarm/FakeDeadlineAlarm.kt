package dev.nightjar.mast.app.wiring.alarm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** A [DeadlineAlarm] for tests: [fire] makes the alarm go off, [armed] lists each time that was set. */
class FakeDeadlineAlarm : DeadlineAlarm {
    private val count = MutableStateFlow(0L)

    /** Each value given to [set], in order. */
    val armed = mutableListOf<Long?>()

    override val fired: StateFlow<Long> get() = count

    override fun set(wallMs: Long?) {
        armed += wallMs
    }

    /** The alarm goes off. */
    fun fire() {
        count.update { it + 1L }
    }
}
