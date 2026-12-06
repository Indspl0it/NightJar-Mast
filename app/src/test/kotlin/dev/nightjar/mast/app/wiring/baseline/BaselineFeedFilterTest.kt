package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import org.junit.Test

/** The area learning and the observed time follow only the events that can change the answer. */
class BaselineFeedFilterTest {
    private val filter = EventFilter(types = BaselineWiringModule.CELL_CONTEXT_TYPES)

    private fun event() = NormalizedEvent(seq = 1L, ts_elapsed_ns = 1L, ts_wall_ms = 1L, sim = 0, confidence = Confidence.CONFIDENCE_HIGH)

    @Test
    fun `cell, registration and position events reach the two collectors`() {
        assertTrue(filter.matches(event().copy(cell_observed = CellObserved())))
        assertTrue(filter.matches(event().copy(registration_state = RegistrationState())))
        assertTrue(filter.matches(event().copy(position_observed = PositionObserved())))
    }

    @Test
    fun `high-rate signalling events do not reach the two collectors`() {
        assertFalse(filter.matches(event().copy(identity_requested = IdentityRequested())))
        assertFalse(filter.matches(event().copy(reject_received = RejectReceived())))
        assertFalse(filter.matches(event().copy(rrc_event_observed = RrcEventObserved())))
        assertFalse(filter.matches(event()))
    }

    @Test
    fun `the set holds only the types that change the serving network, the area or the position`() {
        assertEquals(
            setOf(
                EventType.CELL_OBSERVED,
                EventType.SYSTEM_INFO_OBSERVED,
                EventType.NET_TYPE_CHANGED,
                EventType.REGISTRATION_STATE,
                EventType.SIM_CHANGED,
                EventType.POSITION_OBSERVED,
            ),
            BaselineWiringModule.CELL_CONTEXT_TYPES,
        )
    }
}
