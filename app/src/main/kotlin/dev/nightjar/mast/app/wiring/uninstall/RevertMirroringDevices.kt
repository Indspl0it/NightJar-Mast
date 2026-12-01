package dev.nightjar.mast.app.wiring.uninstall

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.disable_log_upload.PackageState
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingNamespace
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingRead
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsSettingPort
import dev.nightjar.mast.enforcement.actions.support.PackageChange

/**
 * A [LogUploadDevice] that tells the bridge ([ShellRevertMirror]) about each package it disables
 * and each setting it changes, before the change, so that an uninstall puts them back. The log
 * upload action and the carrier app inventory both change packages through this device.
 *
 * - A package is mirrored only when it is enabled before the disable: a package that the user
 *   disabled before stays disabled after an uninstall.
 * - A setting is mirrored with the value read just before the write.
 * - When the old state or value cannot be read, the change is made anyway and
 *   [ShellRevertMirror.oldValueNotSaved] reports that the old value was not saved.
 */
class RevertMirroringLogUploadDevice(
    private val delegate: LogUploadDevice,
    private val mirror: ShellRevertMirror,
) : LogUploadDevice by delegate {

    override suspend fun setPackageEnabled(pkg: String, enabled: Boolean): PackageChange {
        if (!enabled) {
            val state = delegate.packageState(pkg)
            if (state == null) mirror.oldValueNotSaved("package $pkg")
            if (state == PackageState.ENABLED) mirror.packageDisabling(pkg)
        }
        val change = delegate.setPackageEnabled(pkg, enabled)
        if (enabled && change.done) mirror.packageEnabled(pkg)
        return change
    }

    override suspend fun writeSetting(namespace: SettingNamespace, key: String, value: String?): Boolean {
        val before = delegate.readSetting(namespace, key)
        if (before is SettingRead.Value) {
            mirror.settingChanging(namespace.key, key, before.value, value)
        } else {
            mirror.oldValueNotSaved("setting ${namespace.key}:$key")
        }
        return delegate.writeSetting(namespace, key, value)
    }
}

/**
 * An [AgpsSettingPort] that tells the bridge ([ShellRevertMirror]) the A-GPS setting from before
 * each change, so that an uninstall puts it back. When the setting cannot be read, the change is
 * made anyway and [ShellRevertMirror.oldValueNotSaved] reports that the old value was not saved.
 */
class RevertMirroringAgpsPort(
    private val delegate: AgpsSettingPort,
    private val mirror: ShellRevertMirror,
) : AgpsSettingPort by delegate {

    override suspend fun set(enabled: Boolean): ControlResult {
        val before = delegate.isEnabled()
        if (before != null) {
            mirror.settingChanging(GLOBAL, SETTING, valueOf(before), valueOf(enabled))
        } else {
            mirror.oldValueNotSaved("the A-GPS setting")
        }
        return delegate.set(enabled)
    }

    private fun valueOf(enabled: Boolean): String = if (enabled) ON else OFF

    private companion object {
        const val GLOBAL = "global"
        const val SETTING = "assisted_gps_enabled"
        const val ON = "1"
        const val OFF = "0"
    }
}
