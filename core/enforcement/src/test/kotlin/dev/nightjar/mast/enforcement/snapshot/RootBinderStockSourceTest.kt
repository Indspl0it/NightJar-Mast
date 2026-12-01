package dev.nightjar.mast.enforcement.snapshot

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.LoopbackLauncher
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.NetworkTypeReason
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.enforcement.runtime.FakeLog
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test

class RootBinderStockSourceTest {
    private val launcher = LoopbackLauncher()
    private val log = FakeLog()

    private fun TestScope.source() = RootBinderStockSource(
        RootBinderInvoker(launcher, StandardTestDispatcher(testScheduler), RootBinderInvoker.CALL_TIMEOUT, log),
    )

    @Test
    fun `the global scope gives the toggles that are not per SIM under their journal names`() = runTest {
        launcher.calls.toggles[RootToggle.NULL_CIPHER_AND_INTEGRITY to null] = false

        val items = source().read(SnapshotScope.GLOBAL, -1, null)

        assertThat(items).containsExactly(
            StockItem.value(StockKeys.toggle(RootToggle.NULL_CIPHER_AND_INTEGRITY.code, null), "false"),
            StockItem.value(StockKeys.toggle(RootToggle.CELLULAR_IDENTIFIER_DISCLOSURE.code, null), "true"),
            StockItem.value(StockKeys.toggle(RootToggle.SECURITY_ALGORITHMS_UPDATED.code, null), "true"),
        )
        assertThat(StockKeys.toggle(1, null)).isEqualTo("rootbinder:toggle:1:all")
    }

    @Test
    fun `a SIM scope gives both network type reasons, the per SIM toggles and the GNSS lock`() = runTest {
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L
        launcher.calls.masks[11 to NetworkTypeReason.ENABLE_2G] = 0b110L
        launcher.calls.toggles[RootToggle.N1_MODE to 11] = false
        launcher.calls.gpsLocks[11] = 2

        val items = source().read(SnapshotScope.SIM, 0, null).associateBy { it.key }

        assertThat(items[StockKeys.nettype(0, 0)]).isEqualTo(StockItem.value(StockKeys.nettype(0, 0), NetworkTypeBits.toHex(0b101L)))
        assertThat(items[StockKeys.nettype(3, 0)]).isEqualTo(StockItem.value(StockKeys.nettype(3, 0), NetworkTypeBits.toHex(0b110L)))
        assertThat(items[StockKeys.toggle(RootToggle.N1_MODE.code, 0)]!!.value).isEqualTo("false")
        assertThat(items[StockKeys.toggle(RootToggle.IMS_VOLTE.code, 0)]!!.value).isEqualTo("true")
        assertThat(items[StockKeys.gpsLock(0)]).isEqualTo(StockItem.value(StockKeys.gpsLock(0), "2"))
    }

    @Test
    fun `a carrier configuration without a GNSS lock reads as absent`() = runTest {
        val items = source().read(SnapshotScope.SIM, 0, null).associateBy { it.key }

        assertThat(items[StockKeys.gpsLock(0)]).isEqualTo(StockItem.absent(StockKeys.gpsLock(0)))
    }

    @Test
    fun `a read that fails is an unknown item with its reason and not a guess`() = runTest {
        launcher.calls.missing = true

        val items = source().read(SnapshotScope.SIM, 0, null)

        assertThat(items).isNotEmpty()
        assertThat(items.map { it.state }.toSet()).containsExactly(StockState.UNKNOWN)
        assertThat(items.map { it.reason }.toSet()).containsExactly("api_missing")
    }

    @Test
    fun `an empty slot gives unknown items with the no subscription reason`() = runTest {
        launcher.calls.subscriptions.remove(1)

        val items = source().read(SnapshotScope.SIM, 1, null)

        assertThat(items.map { it.reason }.toSet()).containsExactly("no_subscription")
    }

    @Test
    fun `only the wanted keys are read`() = runTest {
        val only = setOf(StockKeys.nettype(0, 0))

        val items = source().read(SnapshotScope.SIM, 0, only)

        assertThat(items.map { it.key }).containsExactly(StockKeys.nettype(0, 0))
        assertThat(launcher.calls.calls).containsExactly("getAllowedNetworkTypesForReason")
    }

    @Test
    fun `a slot below zero in the SIM scope gives nothing`() = runTest {
        assertThat(source().read(SnapshotScope.SIM, -1, null)).isEmpty()
    }
}
