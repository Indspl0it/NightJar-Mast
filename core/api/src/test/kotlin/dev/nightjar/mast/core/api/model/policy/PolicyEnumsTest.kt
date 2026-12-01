package dev.nightjar.mast.core.api.model.policy

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PolicyEnumsTest {

    private val lowerSnake = Regex("[a-z][a-z0-9_]*")

    @Test
    fun levelHasExactlyWatchGuardLockdown() {
        assertThat(Level.entries.map { it.name })
            .containsExactly("WATCH", "GUARD", "LOCKDOWN")
            .inOrder()
    }

    @Test
    fun lockdownEndHasExactlyOneHourHereUntilStopped() {
        assertThat(LockdownEnd.entries.map { it.name })
            .containsExactly("ONE_HOUR", "HERE", "UNTIL_STOPPED")
            .inOrder()
    }

    @Test
    fun journalStateHasExactlyTheFiveTransactionStates() {
        assertThat(JournalState.entries.map { it.name })
            .containsExactly("BEGUN", "COMMITTED", "ABORTED", "FAILED", "REVERTED")
            .inOrder()
    }

    @Test
    fun everyKeyIsTheLowerCaseName() {
        val pairs = Level.entries.map { it.name to it.key } +
            JournalState.entries.map { it.name to it.key }

        pairs.forEach { (name, key) ->
            assertThat(key).matches(lowerSnake.pattern)
            assertThat(key).isEqualTo(name.lowercase())
        }
    }

    @Test
    fun lockdownEndKeysMatchTheStoreTextValues() {
        assertThat(LockdownEnd.entries.map { it.key })
            .containsExactly("one_hour", "here", "until_stop")
            .inOrder()
        LockdownEnd.entries.forEach { assertThat(it.key).matches(lowerSnake.pattern) }
    }

    @Test
    fun fromKeyReturnsTheEntryForEachKey() {
        Level.entries.forEach { assertThat(Level.fromKey(it.key)).isEqualTo(it) }
        LockdownEnd.entries.forEach { assertThat(LockdownEnd.fromKey(it.key)).isEqualTo(it) }
        JournalState.entries.forEach { assertThat(JournalState.fromKey(it.key)).isEqualTo(it) }
    }

    @Test
    fun fromKeyReturnsNullForAnUnknownKey() {
        assertThat(Level.fromKey("panic")).isNull()
        assertThat(LockdownEnd.fromKey("ONE_HOUR")).isNull()
        assertThat(JournalState.fromKey("pending")).isNull()
    }

    @Test
    fun journalStateKeysMatchTheStoreTextValues() {
        assertThat(JournalState.entries.map { it.key })
            .containsExactly("begun", "committed", "aborted", "failed", "reverted")
    }

    @Test
    fun oneHourIsSixtyMinutesInMilliseconds() {
        assertThat(LockdownEnd.ONE_HOUR_MS).isEqualTo(3_600_000L)
    }
}
