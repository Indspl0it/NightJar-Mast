package dev.nightjar.mast.ui.settings.home

import android.content.Context
import android.os.Build
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** The phone name and the app version for the About row. */
interface SettingsDeviceInfo {
    /** The name of the phone, for example "OnePlus 13". Null when not known. */
    val deviceName: String?

    /** The app version name. Null when not known. */
    val versionName: String?
}

/** [SettingsDeviceInfo] from the system. Every read error gives null. */
internal class AndroidSettingsDeviceInfo @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsDeviceInfo {
    override val deviceName: String? by lazy {
        val userName = runCatching {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        }.getOrNull()
        userName?.trim()?.takeIf { it.isNotEmpty() }
            ?: listOf(Build.MANUFACTURER, Build.MODEL)
                .mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
                .joinToString(" ")
                .takeIf { it.isNotEmpty() }
    }

    override val versionName: String? by lazy {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
