package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.core.api.event.EventType
import org.junit.Test

/** Which SIM lanes get a device-wide event, and which of them get only a state copy of it. */
class DeviceEventRoutingTest {
    private val modemCrash = EventTypeNames.nameOf(EventType.MODEM_CRASH)
    private val cell = EventTypeNames.nameOf(EventType.CELL_OBSERVED)
    private val netType = EventTypeNames.nameOf(EventType.NET_TYPE_CHANGED)

    @Test
    fun aModemRestartReachesEveryOpenSimLane() {
        assertThat(DeviceEventRouting.simLanesFor(modemCrash, listOf(0, 1))).containsExactly(0, 1).inOrder()
    }

    @Test
    fun aContextEventReachesEveryOpenSimLane() {
        assertThat(DeviceEventRouting.simLanesFor(netType, listOf(0, 1))).containsExactly(0, 1).inOrder()
    }

    @Test
    fun aPositionAndTheNetworkTimeReachEveryOpenSimLaneInFull() {
        val position = EventTypeNames.nameOf(EventType.POSITION_OBSERVED)
        val time = EventTypeNames.nameOf(EventType.NETWORK_TIME_OBSERVED)
        assertThat(DeviceEventRouting.simLanesFor(position, listOf(0, 1))).containsExactly(0, 1).inOrder()
        assertThat(DeviceEventRouting.simLanesFor(time, listOf(0, 1))).containsExactly(0, 1).inOrder()
        assertThat(DeviceEventRouting.isStateOnlyCopy(position, 1, listOf(0, 1))).isFalse()
    }

    @Test
    fun anyOtherDeviceWideEventReachesTheLowestSimLaneOnly() {
        assertThat(DeviceEventRouting.simLanesFor(cell, listOf(1, 0))).containsExactly(0)
    }

    @Test
    fun noOpenLaneOrAnUnknownTypeReachesNoSimLane() {
        assertThat(DeviceEventRouting.simLanesFor(modemCrash, emptyList())).isEmpty()
        assertThat(DeviceEventRouting.simLanesFor(null as String?, listOf(0, 1))).isEmpty()
    }

    @Test
    fun everyLaneButTheLowestGetsAStateOnlyCopyOfAModemRestart() {
        val open = listOf(0, 1, 2)
        assertThat(DeviceEventRouting.isStateOnlyCopy(modemCrash, 0, open)).isFalse()
        assertThat(DeviceEventRouting.isStateOnlyCopy(modemCrash, 1, open)).isTrue()
        assertThat(DeviceEventRouting.isStateOnlyCopy(modemCrash, 2, open)).isTrue()
    }

    @Test
    fun aLoneLaneOrAnotherTypeNeverGetsAStateOnlyCopy() {
        assertThat(DeviceEventRouting.isStateOnlyCopy(modemCrash, 0, listOf(0))).isFalse()
        assertThat(DeviceEventRouting.isStateOnlyCopy(netType, 1, listOf(0, 1))).isFalse()
        assertThat(DeviceEventRouting.isStateOnlyCopy(cell, 1, listOf(0, 1))).isFalse()
        assertThat(DeviceEventRouting.isStateOnlyCopy(null, 1, listOf(0, 1))).isFalse()
        assertThat(DeviceEventRouting.isStateOnlyCopy(modemCrash, 1, emptyList())).isFalse()
    }
}
