package dev.nightjar.mast.app.wiring.snapshot

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.oem.OplusSaModeStockSource
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.enforcement.actions.radio_kill_switch.AirplaneModePort
import dev.nightjar.mast.enforcement.snapshot.SnapshotScope
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.enforcement.snapshot.StockKeys
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeAction
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeConfig
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeConfigSource
import dev.nightjar.mast.oem.oplus.samode.OplusSaModePort
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

class SnapshotSourcesTest {
    private class Airplane(private val on: Boolean?) : AirplaneModePort {
        override suspend fun isOn(): Boolean? = on

        override suspend fun set(on: Boolean): ControlResult = ControlResult.Done(null)
    }

    private class Oplus(private val modes: Map<Int, Int>) : OplusSaModePort {
        override suspend fun read(slot: Int): Int? = modes[slot]

        override suspend fun write(slot: Int, mode: Int): Boolean = true
    }

    private val config = OplusSaModeConfig("oplus_telephony_ext", 49, 50, 1001, 1, 4)

    @Test
    fun `the airplane source gives the mode in the global scope only`() = runTest {
        assertThat(AirplaneStockSource(Airplane(true)).read(SnapshotScope.GLOBAL, -1, null))
            .containsExactly(StockItem.value(StockKeys.AIRPLANE, "1"))
        assertThat(AirplaneStockSource(Airplane(false)).read(SnapshotScope.GLOBAL, -1, null))
            .containsExactly(StockItem.value(StockKeys.AIRPLANE, "0"))
        assertThat(AirplaneStockSource(Airplane(true)).read(SnapshotScope.SIM, 0, null)).isEmpty()
    }

    @Test
    fun `an airplane mode that cannot be read is unknown and an item that is not wanted is skipped`() = runTest {
        assertThat(AirplaneStockSource(Airplane(null)).read(SnapshotScope.GLOBAL, -1, null))
            .containsExactly(StockItem.unknown(StockKeys.AIRPLANE, "read_failed"))
        assertThat(AirplaneStockSource(Airplane(true)).read(SnapshotScope.GLOBAL, -1, setOf("other"))).isEmpty()
    }

    @Test
    fun `the OPLUS source gives the 5G mode of the slot`() = runTest {
        val source = OplusSaModeStockSource(OplusSaModeConfigSource { config }, Oplus(mapOf(0 to 3)))

        assertThat(source.read(SnapshotScope.SIM, 0, null))
            .containsExactly(StockItem.value(OplusSaModeAction.STOCK_KEY, "3"))
        assertThat(source.read(SnapshotScope.SIM, 1, null))
            .containsExactly(StockItem.unknown(OplusSaModeAction.STOCK_KEY, "read_failed"))
        assertThat(source.read(SnapshotScope.GLOBAL, -1, null)).isEmpty()
        assertThat(source.read(SnapshotScope.SIM, 0, setOf("other"))).isEmpty()
    }

    @Test
    fun `a phone without the OPLUS profile gives nothing and reads nothing`() = runTest {
        val source = OplusSaModeStockSource(OplusSaModeConfigSource { null }, Oplus(mapOf(0 to 3)))

        assertThat(source.read(SnapshotScope.SIM, 0, null)).isEmpty()
    }

    @Test
    fun `a serial number is digits only, with the F fill cut off, and at most 22 characters`() {
        assertThat(SubscriptionSimSerialSource.digitsOf("8991000000000000001")).isNotNull()
        assertThat(SubscriptionSimSerialSource.digitsOf("89910000000000000F")?.toString(Charsets.US_ASCII)).isEqualTo("89910000000000000")
        assertThat(SubscriptionSimSerialSource.digitsOf("8991A0")).isNull()
        assertThat(SubscriptionSimSerialSource.digitsOf("")).isNull()
        assertThat(SubscriptionSimSerialSource.digitsOf("8991 0000")).isNull()
        assertThat(SubscriptionSimSerialSource.digitsOf("8991x")).isNull()
        assertThat(SubscriptionSimSerialSource.digitsOf("1".repeat(23))).isNull()
    }

    @Test
    fun `the serial source gives the digits of a slot, null for a slot without one, and sorted present slots`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val source = SubscriptionSimSerialSource(
                serials = { mapOf(0 to "8991000000000000001", 1 to "") },
                present = { listOf(1, 0, 1) },
                io = dispatcher,
            )

            assertThat(source.presentSlots()).containsExactly(0, 1).inOrder()
            assertThat(source.serialDigits(0)!!.toString(Charsets.US_ASCII)).isEqualTo("8991000000000000001")
            assertThat(source.serialDigits(1)).isNull()
            assertThat(source.serialDigits(2)).isNull()
        }
}
