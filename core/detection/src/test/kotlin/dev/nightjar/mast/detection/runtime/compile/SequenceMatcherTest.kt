package dev.nightjar.mast.detection.runtime.compile

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.detection.dsl.GuardContext
import org.junit.Test

class SequenceMatcherTest {

    private val timers = CompileFixtures.sequence(CompileFixtures.TIMERS)
    private val none: GuardContext = GuardContext.NOTHING_KNOWN

    private fun name(matcher: SequenceMatcher, state: SequenceState): String = matcher.states[state.state]

    @Test
    fun transitionIndexHoldsOnlyTheTransitionsOfStateAndEventType() {
        // States: start 0, counting 1, waiting 2, done 3.
        assertThat(timers.candidateCount(0, "RegistrationState")).isEqualTo(1)
        assertThat(timers.candidateCount(0, "IdentityRequested")).isEqualTo(0)
        assertThat(timers.candidateCount(2, "IdentityRequested")).isEqualTo(2)
        // Timer transitions are not in the event index.
        assertThat(timers.candidateCount(1, "RegistrationState")).isEqualTo(0)
        assertThat(timers.candidateCount(99, "IdentityRequested")).isEqualTo(0)
    }

    @Test
    fun eventThatIsNotConsumedChangesNothing() {
        val start = timers.initialState(0L)
        val step = timers.onEvent(start, "PagingObserved", 5L, none)
        assertThat(step.state).isEqualTo(start)
        assertThat(step.fired).isEmpty()
    }

    @Test
    fun afterEventCountFiresOnTheNthConsumedEventInTheState() {
        var state = timers.onEvent(timers.initialState(0L), "RegistrationState", 1L, none).state
        assertThat(name(timers, state)).isEqualTo("counting")

        state = timers.onEvent(state, "SecurityModeObserved", 2L, none).state
        state = timers.onEvent(state, "RegistrationState", 3L, none).state
        assertThat(name(timers, state)).isEqualTo("counting")
        assertThat(state.eventsInState).isEqualTo(2)

        val third = timers.onEvent(state, "IdentityRequested", 4L, none)
        assertThat(name(timers, third.state)).isEqualTo("waiting")
        assertThat(third.state.enteredAtNs).isEqualTo(4L)
        assertThat(third.state.eventsInState).isEqualTo(0)
        assertThat(third.emissions.map { it.reason }).containsExactly("three_events")
        assertThat(third.fired.single().transitionIndex).isEqualTo(1)
    }

    @Test
    fun onWithAfterDurationMatchesOnlyAfterTheWaitAndFirstMatchWins() {
        val waiting = SequenceState(2, 0L, 0)

        // 9 s after entry: the late transition waits, so the early one (next in order) fires.
        val early = timers.onEvent(waiting, "IdentityRequested", 9 * SECOND, none)
        assertThat(early.emissions.map { it.reason }).containsExactly("early_request")
        assertThat(name(timers, early.state)).isEqualTo("waiting")
        // A self transition by an event keeps the entry time, so it does not extend the timeout.
        assertThat(early.state.enteredAtNs).isEqualTo(0L)
        assertThat(early.state.eventsInState).isEqualTo(1)

        // 10 s after entry: the late transition is first in order and fires alone.
        val late = timers.onEvent(early.state, "IdentityRequested", 10 * SECOND, none)
        assertThat(late.emissions.map { it.reason }).containsExactly("late_request")
        assertThat(name(timers, late.state)).isEqualTo("done")
    }

    @Test
    fun eventSelfTransitionStillCountsTowardsTheCountTimerOfTheState() {
        val loop = CompileFixtures.sequence(CompileFixtures.SELF_LOOP_COUNT)
        var state = loop.initialState(0L)

        val first = loop.onEvent(state, "IdentityRequested", 1L, none)
        assertThat(first.emissions.map { it.reason }).containsExactly("request_seen")
        assertThat(first.state).isEqualTo(SequenceState(0, 0L, 1))
        state = first.state

        val second = loop.onEvent(state, "IdentityRequested", 2L, none)
        assertThat(second.emissions.map { it.reason }).containsExactly("request_seen")
        assertThat(second.state.eventsInState).isEqualTo(2)
        state = second.state

        // The third event fires the self transition, then the count timer with the new count.
        val third = loop.onEvent(state, "IdentityRequested", 3L, none)
        assertThat(third.fired.map { it.transitionIndex }).containsExactly(0, 1).inOrder()
        assertThat(third.emissions.map { it.reason }).containsExactly("request_seen", "three_requests").inOrder()
        assertThat(third.state).isEqualTo(SequenceState(1, 3L, 0))
    }

    @Test
    fun durationTimerFiresOnTickAndEntersAtTheDueTime() {
        val waiting = SequenceState(2, 1_000L, 0)
        assertThat(timers.nextDeadlineNs(waiting)).isEqualTo(1_000L + 5 * MINUTE)

        val before = timers.onTick(waiting, 1_000L + 5 * MINUTE - 1, none)
        assertThat(before.fired).isEmpty()
        assertThat(before.state).isEqualTo(waiting)

        val due = timers.onTick(waiting, 1_000L + 6 * MINUTE, none)
        assertThat(due.fired.single().to).isEqualTo("start")
        assertThat(due.fired.single().atNs).isEqualTo(1_000L + 5 * MINUTE)
        assertThat(due.state).isEqualTo(SequenceState(0, 1_000L + 5 * MINUTE, 0))
    }

    @Test
    fun dueTimerFiresBeforeTheEventIsMatched() {
        val waiting = SequenceState(2, 0L, 0)
        // At 6 min the 5 min timer is due first. The event then arrives in start, which has no
        // IdentityRequested transition, so no request finding is made.
        val step = timers.onEvent(waiting, "IdentityRequested", 6 * MINUTE, none)
        assertThat(step.fired.map { it.to }).containsExactly("start")
        assertThat(step.emissions).isEmpty()
        assertThat(name(timers, step.state)).isEqualTo("start")
        assertThat(step.state.eventsInState).isEqualTo(1)
    }

    @Test
    fun timerBackToTheSameStateRestartsTheWaitAndFiresOncePerPeriod() {
        val done = SequenceState(3, 0L, 0)
        val step = timers.onTick(done, 3 * MINUTE + 30 * SECOND, none)
        assertThat(step.fired.map { it.atNs }).containsExactly(MINUTE, 2 * MINUTE, 3 * MINUTE).inOrder()
        assertThat(step.emissions.map { it.reason }).containsExactly("watchdog", "watchdog", "watchdog")
        assertThat(step.state).isEqualTo(SequenceState(3, 3 * MINUTE, 0))
        assertThat(step.timerChainLimited).isFalse()
    }

    @Test
    fun longGapStopsAtTheTimerChainLimitAndTheNextTickContinues() {
        val done = SequenceState(3, 0L, 0)
        val now = (SequenceMatcher.MAX_TIMER_CHAIN + 10) * MINUTE
        val first = timers.onTick(done, now, none)
        assertThat(first.fired).hasSize(SequenceMatcher.MAX_TIMER_CHAIN)
        assertThat(first.timerChainLimited).isTrue()

        val second = timers.onTick(first.state, now, none)
        assertThat(second.fired).hasSize(10)
        assertThat(second.timerChainLimited).isFalse()
        assertThat(second.state.enteredAtNs).isEqualTo(now)
    }

    @Test
    fun eventOutOfOrderCountsAsNoTimeElapsed() {
        val waiting = SequenceState(2, 100 * SECOND, 0)
        val step = timers.onEvent(waiting, "IdentityRequested", 50 * SECOND, none)
        assertThat(step.emissions.map { it.reason }).containsExactly("early_request")
        assertThat(timers.onTick(waiting, 50 * SECOND, none).fired).isEmpty()
    }

    @Test
    fun invalidStateFromACheckpointStartsAgainFromTheFirstState() {
        val bad = SequenceState(42, 0L, 0)
        val step = timers.onEvent(bad, "RegistrationState", 7L, none)
        assertThat(step.stateReset).isTrue()
        assertThat(name(timers, step.state)).isEqualTo("counting")

        val negative = timers.onTick(SequenceState(1, 0L, -3), 9L, none)
        assertThat(negative.stateReset).isTrue()
        assertThat(negative.state).isEqualTo(timers.initialState(9L))
        assertThat(timers.nextDeadlineNs(bad)).isNull()
    }

    @Test
    fun eventCountStopsAtIntMax() {
        val waiting = SequenceState(2, 0L, Int.MAX_VALUE)
        val step = timers.onEvent(waiting, "SecurityModeObserved", SECOND, none)
        assertThat(step.state.eventsInState).isEqualTo(Int.MAX_VALUE)
    }

    @Test
    fun timeNearLongMaxDoesNotOverflow() {
        val waiting = SequenceState(2, Long.MAX_VALUE - 10, 0)
        assertThat(timers.nextDeadlineNs(waiting)).isEqualTo(Long.MAX_VALUE)
        assertThat(timers.onTick(waiting, Long.MAX_VALUE - 5, none).fired).isEmpty()
        assertThat(SequenceMatcher.elapsed(Long.MIN_VALUE, Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE)
        assertThat(SequenceMatcher.saturatingAdd(Long.MIN_VALUE, -1L)).isEqualTo(Long.MIN_VALUE)
    }

    @Test
    fun sameInputsGiveTheSameSteps() {
        val events = listOf("RegistrationState", "IdentityRequested", "IdentityRequested", "SecurityModeObserved", "IdentityRequested")
        fun run(): List<SequenceStep> {
            var state = timers.initialState(0L)
            return events.mapIndexed { i, type ->
                timers.onEvent(state, type, (i + 1) * 4 * SECOND, none).also { state = it.state }
            }
        }
        assertThat(run()).isEqualTo(run())
    }

    // The runtime fixture: the identity request sequence analyzer, version 5. Each test below is
    // one transition and its documented output (see CompileFixtures.IDENTITY_REQUEST_SEQUENCE).

    private val identity = CompileFixtures.sequence(CompileFixtures.IDENTITY_REQUEST_SEQUENCE)
    private val attaching = SequenceState(1, 0L, 0)
    private val secured = SequenceState(2, 0L, 0)

    @Test
    fun identitySequenceTransition0RegistrationStartsAttaching() {
        val step = identity.onEvent(identity.initialState(0L), "RegistrationState", SECOND, none)
        assertThat(step.fired.single().transitionIndex).isEqualTo(0)
        assertThat(name(identity, step.state)).isEqualTo("attaching")
        assertThat(step.emissions).isEmpty()
    }

    @Test
    fun identitySequenceTransition1ImsiBeforeSecurityIsHigh() {
        val context = TestContext.identity("IMSI", "NONE").apply { attachWindow = false }
        val step = identity.onEvent(attaching, "IdentityRequested", SECOND, context)
        val emission = step.emissions.single()
        assertThat(emission).isEqualTo(Emission("imsi_before_security", RawSeverity.HIGH, false, 1))
        assertThat(name(identity, step.state)).isEqualTo("attaching")
    }

    @Test
    fun identitySequenceTransition2ImsiInAttachWindowAbroadIsLow() {
        val context = TestContext.identity("IMSI", "NAS_SECURE").apply {
            attachWindow = true
            homeNetwork = false
        }
        val step = identity.onEvent(attaching, "IdentityRequested", SECOND, context)
        assertThat(step.emissions.single()).isEqualTo(Emission("imsi_in_attach_window_abroad", RawSeverity.LOW, false, 2))
        assertThat(name(identity, step.state)).isEqualTo("attaching")
    }

    @Test
    fun identitySequenceTransition3SecurityModeMovesToSecured() {
        val step = identity.onEvent(attaching, "SecurityModeObserved", SECOND, none)
        assertThat(step.fired.single().transitionIndex).isEqualTo(3)
        assertThat(name(identity, step.state)).isEqualTo("secured")
        assertThat(step.emissions).isEmpty()
    }

    @Test
    fun identitySequenceTransition4ImeiAfterSecurityIsInfo() {
        val step = identity.onEvent(secured, "IdentityRequested", SECOND, TestContext.identity("IMEI"))
        assertThat(step.emissions.single()).isEqualTo(Emission("imei_after_security", RawSeverity.INFO, false, 4))
        assertThat(name(identity, step.state)).isEqualTo("secured")
    }

    @Test
    fun identitySequenceTransition5ThirtyMinutesInSecuredGoesBackToIdle() {
        assertThat(identity.onTick(secured, 30 * MINUTE - 1, none).fired).isEmpty()
        val step = identity.onTick(secured, 30 * MINUTE, none)
        assertThat(step.fired.single().transitionIndex).isEqualTo(5)
        assertThat(name(identity, step.state)).isEqualTo("idle")
    }

    @Test
    fun identitySequenceUnknownContextMakesNoFindingAndKeepsTheState() {
        // The security state and the attach window are not known, so neither IMSI guard is true.
        val step = identity.onEvent(attaching, "IdentityRequested", SECOND, TestContext.identity("IMSI"))
        assertThat(step.emissions).isEmpty()
        assertThat(name(identity, step.state)).isEqualTo("attaching")
        assertThat(step.state.eventsInState).isEqualTo(1)
    }

    @Test
    fun identitySequenceFullRunGivesTheDocumentedFindings() {
        var state = identity.initialState(0L)
        val out = mutableListOf<Emission>()
        fun feed(type: String, at: Long, context: GuardContext) {
            val step = identity.onEvent(state, type, at, context)
            out += step.emissions
            state = step.state
        }
        feed("RegistrationState", 1 * SECOND, none)
        feed("IdentityRequested", 2 * SECOND, TestContext.identity("IMSI", "NONE").apply { attachWindow = false })
        feed("SecurityModeObserved", 3 * SECOND, none)
        feed("IdentityRequested", 4 * SECOND, TestContext.identity("IMEI"))
        val tick = identity.onTick(state, 3 * SECOND + 30 * MINUTE, none)

        assertThat(out.map { it.reason to it.severity }).containsExactly(
            "imsi_before_security" to RawSeverity.HIGH,
            "imei_after_security" to RawSeverity.INFO,
        ).inOrder()
        assertThat(name(identity, tick.state)).isEqualTo("idle")
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val MINUTE = 60 * SECOND
    }
}
