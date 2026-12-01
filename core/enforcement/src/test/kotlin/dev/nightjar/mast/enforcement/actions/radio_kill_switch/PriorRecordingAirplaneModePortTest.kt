package dev.nightjar.mast.enforcement.actions.radio_kill_switch

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.snapshot.PutBack
import dev.nightjar.mast.enforcement.snapshot.StockCaptureGate
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.enforcement.snapshot.StockKeys
import dev.nightjar.mast.enforcement.snapshot.StockPriorRecorder
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

class PriorRecordingAirplaneModePortTest {
    private class Airplane(var on: Boolean?) : AirplaneModePort {
        val sets = mutableListOf<Boolean>()

        override suspend fun isOn(): Boolean? = on

        override suspend fun set(on: Boolean): ControlResult {
            sets += on
            this.on = on
            return ControlResult.Done(null)
        }
    }

    private val order = mutableListOf<String>()
    private val kept = mutableListOf<Pair<StockItem, Int>>()
    private var keep = true
    private val log = FakeLog()
    private var ready = true
    private val gate = StockCaptureGate { slot ->
        order += "gate:$slot"
        ready
    }
    private val priors = StockPriorRecorder { item, slot ->
        order += "record"
        if (keep) kept += item to slot
        keep
    }

    @Test
    fun `the mode before the first change is kept after the gate and before the change`() = runTest {
        val airplane = Airplane(on = false)
        val port = PriorRecordingAirplaneModePort(airplane, priors, gate, log)

        val result = port.set(true)

        assertThat(result).isEqualTo(ControlResult.Done(null))
        assertThat(order).containsExactly("gate:null", "record").inOrder()
        assertThat(kept).containsExactly(StockItem.value(StockKeys.AIRPLANE, "0") to -1)
        assertThat(airplane.sets).containsExactly(true)
        assertThat(log.messages).isEmpty()
    }

    @Test
    fun `a mode that is not kept still changes and the log says the old value was not saved`() = runTest {
        keep = false
        val airplane = Airplane(on = false)
        val port = PriorRecordingAirplaneModePort(airplane, priors, gate, log)

        val result = port.set(true)

        assertThat(result).isEqualTo(ControlResult.Done(null))
        assertThat(airplane.sets).containsExactly(true)
        assertThat(log.messages).hasSize(1)
        assertThat(log.messages.single()).contains("not saved")
    }

    @Test
    fun `a change before the snapshot is finished runs at once and is reported`() = runTest {
        ready = false
        val airplane = Airplane(on = false)
        val port = PriorRecordingAirplaneModePort(airplane, priors, gate, log)

        val result = port.set(true)

        assertThat(result).isEqualTo(ControlResult.Done(null))
        assertThat(airplane.sets).containsExactly(true)
        assertThat(log.messages).hasSize(1)
    }

    @Test
    fun `the later turn-off of a power cycle needs no new record and is never refused for one`() = runTest {
        val airplane = Airplane(on = false)
        val port = PriorRecordingAirplaneModePort(airplane, priors, gate, log)
        port.set(true)
        keep = false

        val result = port.set(false)

        assertThat(result).isEqualTo(ControlResult.Done(null))
        assertThat(kept).hasSize(1)
        assertThat(airplane.sets).containsExactly(true, false).inOrder()
    }

    @Test
    fun `a put-back and a change to the mode that is already set pass at once`() = runTest {
        keep = false
        val airplane = Airplane(on = true)
        val port = PriorRecordingAirplaneModePort(airplane, priors, gate, log)

        val same = port.set(true)
        val putBack = withContext(PutBack) { port.set(false) }

        assertThat(same).isEqualTo(ControlResult.Done(null))
        assertThat(putBack).isEqualTo(ControlResult.Done(null))
        assertThat(order.filter { it == "record" }).isEmpty()
    }

    @Test
    fun `a mode that cannot be read is changed without a record`() = runTest {
        val airplane = Airplane(on = null)
        val port = PriorRecordingAirplaneModePort(airplane, priors, gate, log)

        val result = port.set(true)

        assertThat(result).isEqualTo(ControlResult.Done(null))
        assertThat(kept).isEmpty()
    }

    @Test
    fun `a read goes straight through`() = runTest {
        val port = PriorRecordingAirplaneModePort(Airplane(on = true), priors, gate, log)

        assertThat(port.isOn()).isTrue()
        assertThat(order).isEmpty()
    }
}
