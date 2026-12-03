package dev.nightjar.mast.app.wiring.radioactions

import android.os.Process
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.enforcement.actions.root_toggle.SettingGuardPort
import javax.inject.Singleton

/**
 * Binds the setting guard of the toggle actions to the phone-process hook. Without an active hook
 * module the holds wait in the link, and a change by the phone shows as drift.
 */
@Module
@InstallIn(SingletonComponent::class)
object SettingGuardWiringModule {
    @Provides
    @Singleton
    fun settingGuardPort(link: HookHubLink): SettingGuardPort = HubSettingGuardPort(link, Process.myUid())
}
