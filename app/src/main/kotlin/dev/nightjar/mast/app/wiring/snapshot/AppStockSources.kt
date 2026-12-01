package dev.nightjar.mast.app.wiring.snapshot

import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadInventorySource
import dev.nightjar.mast.enforcement.actions.disable_log_upload.PackageState
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingRead
import dev.nightjar.mast.enforcement.actions.radio_kill_switch.AirplaneModePort
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsSettingPort
import dev.nightjar.mast.enforcement.snapshot.FrameworkStockSource
import dev.nightjar.mast.enforcement.snapshot.SnapshotScope
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.enforcement.snapshot.StockKeys

/** The stock airplane mode, in the global scope. */
class AirplaneStockSource(private val airplane: AirplaneModePort) : FrameworkStockSource {
    override suspend fun read(scope: SnapshotScope, slot: Int, only: Set<String>?): List<StockItem> {
        if (scope != SnapshotScope.GLOBAL) return emptyList()
        if (only != null && StockKeys.AIRPLANE !in only) return emptyList()
        return listOf(
            when (airplane.isOn()) {
                true -> StockItem.value(StockKeys.AIRPLANE, "1")
                false -> StockItem.value(StockKeys.AIRPLANE, "0")
                null -> StockItem.unknown(StockKeys.AIRPLANE, "read_failed")
            },
        )
    }
}

/**
 * The stock state of what the device profile lets NightJar change through the root shell: the
 * uploader packages and upload settings of the log upload feature, and the A-GPS setting. The names
 * are the ones the uninstall clean-up uses (`package:<package>`, `setting:<namespace>:<key>`), so
 * that the first value the snapshot holds is the one a later change puts back. A phone whose profile
 * has no log upload inventory gives only the A-GPS item.
 */
class ProfileStockSource(
    private val inventory: LogUploadInventorySource,
    private val device: LogUploadDevice,
    private val agps: AgpsSettingPort,
) : FrameworkStockSource {
    override suspend fun read(scope: SnapshotScope, slot: Int, only: Set<String>?): List<StockItem> {
        if (scope != SnapshotScope.GLOBAL) return emptyList()
        val items = ArrayList<StockItem>()
        inventory.inventory()?.let { list ->
            for (pkg in list.packages) {
                val key = StockKeys.packageState(pkg)
                if (only == null || key in only) items += packageItem(key, device.packageState(pkg))
            }
            for (setting in list.settings) {
                val key = StockKeys.setting(setting.namespace.key, setting.key)
                if (only == null || key in only) {
                    items += settingItem(key, device.readSetting(setting.namespace, setting.key))
                }
            }
        }
        val agpsKey = StockKeys.setting(AGPS_NAMESPACE, AGPS_KEY)
        if (only == null || agpsKey in only) {
            items += when (agps.isEnabled()) {
                true -> StockItem.value(agpsKey, "1")
                false -> StockItem.value(agpsKey, "0")
                null -> StockItem.unknown(agpsKey, READ_FAILED)
            }
        }
        return items
    }

    private fun packageItem(key: String, state: PackageState?): StockItem = when (state) {
        PackageState.ENABLED -> StockItem.value(key, PackageState.ENABLED.key)
        PackageState.DISABLED -> StockItem.value(key, PackageState.DISABLED.key)
        PackageState.NOT_INSTALLED -> StockItem.absent(key)
        null -> StockItem.unknown(key, READ_FAILED)
    }

    private fun settingItem(key: String, read: SettingRead): StockItem = when (read) {
        is SettingRead.Value -> read.value?.let { StockItem.value(key, it) } ?: StockItem.absent(key)
        SettingRead.Unknown -> StockItem.unknown(key, READ_FAILED)
    }

    private companion object {
        const val AGPS_NAMESPACE = "global"
        const val AGPS_KEY = "assisted_gps_enabled"
        const val READ_FAILED = "read_failed"
    }
}
