package dev.nightjar.mast.app.wiring.snapshot

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadInventory
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadInventorySource
import dev.nightjar.mast.enforcement.actions.disable_log_upload.PackageState
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingNamespace
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingRead
import dev.nightjar.mast.enforcement.actions.disable_log_upload.UploadSetting
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsSettingPort
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import dev.nightjar.mast.enforcement.snapshot.SnapshotScope
import dev.nightjar.mast.enforcement.snapshot.StockItem
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ProfileStockSourceTest {
    private class Device(
        val packages: Map<String, PackageState?>,
        val settings: Map<String, SettingRead>,
    ) : LogUploadDevice {
        var writes = 0

        override suspend fun packageState(pkg: String): PackageState? = packages[pkg]

        override suspend fun setPackageEnabled(pkg: String, enabled: Boolean): PackageChange =
            PackageChange.FAILED.also { writes += 1 }

        override suspend fun readSetting(namespace: SettingNamespace, key: String): SettingRead =
            settings["${namespace.key}/$key"] ?: SettingRead.Unknown

        override suspend fun writeSetting(namespace: SettingNamespace, key: String, value: String?): Boolean =
            false.also { writes += 1 }
    }

    private class Agps(private val on: Boolean?) : AgpsSettingPort {
        override suspend fun isEnabled(): Boolean? = on

        override suspend fun set(enabled: Boolean): ControlResult = ControlResult.Done(null)
    }

    private val inventory = LogUploadInventory(
        packages = listOf("com.example.uploader", "com.example.missing", "com.example.broken"),
        settings = listOf(
            UploadSetting(SettingNamespace.SYSTEM, "bug_report", "0"),
            UploadSetting(SettingNamespace.GLOBAL, "no_such_key", "0"),
            UploadSetting(SettingNamespace.SECURE, "unreadable", "0"),
        ),
    )

    private val device = Device(
        packages = mapOf(
            "com.example.uploader" to PackageState.ENABLED,
            "com.example.missing" to PackageState.NOT_INSTALLED,
        ),
        settings = mapOf(
            "system/bug_report" to SettingRead.Value("1"),
            "global/no_such_key" to SettingRead.Value(null),
        ),
    )

    private fun source(inv: LogUploadInventory? = inventory, agps: Boolean? = true) =
        ProfileStockSource(LogUploadInventorySource { inv }, device, Agps(agps))

    @Test
    fun `packages, settings and the A-GPS setting each give an item with the stock state`() = runTest {
        val items = source().read(SnapshotScope.GLOBAL, -1, null)

        assertThat(items).containsExactly(
            StockItem.value("package:com.example.uploader", "enabled"),
            StockItem.absent("package:com.example.missing"),
            StockItem.unknown("package:com.example.broken", "read_failed"),
            StockItem.value("setting:system:bug_report", "1"),
            StockItem.absent("setting:global:no_such_key"),
            StockItem.unknown("setting:secure:unreadable", "read_failed"),
            StockItem.value("setting:global:assisted_gps_enabled", "1"),
        )
    }

    @Test
    fun `the A-GPS setting reads off and unreadable`() = runTest {
        assertThat(source(agps = false).read(SnapshotScope.GLOBAL, -1, setOf("setting:global:assisted_gps_enabled")))
            .containsExactly(StockItem.value("setting:global:assisted_gps_enabled", "0"))
        assertThat(source(agps = null).read(SnapshotScope.GLOBAL, -1, setOf("setting:global:assisted_gps_enabled")))
            .containsExactly(StockItem.unknown("setting:global:assisted_gps_enabled", "read_failed"))
    }

    @Test
    fun `a later read gives only the items that are asked for`() = runTest {
        val items = source().read(SnapshotScope.GLOBAL, -1, setOf("package:com.example.broken"))

        assertThat(items).containsExactly(StockItem.unknown("package:com.example.broken", "read_failed"))
    }

    @Test
    fun `a phone without a log upload inventory still gives the A-GPS item`() = runTest {
        assertThat(source(inv = null).read(SnapshotScope.GLOBAL, -1, null))
            .containsExactly(StockItem.value("setting:global:assisted_gps_enabled", "1"))
    }

    @Test
    fun `a SIM scope gives nothing and the source never writes`() = runTest {
        assertThat(source().read(SnapshotScope.SIM, 0, null)).isEmpty()
        source().read(SnapshotScope.GLOBAL, -1, null)

        assertThat(device.writes).isEqualTo(0)
    }
}
