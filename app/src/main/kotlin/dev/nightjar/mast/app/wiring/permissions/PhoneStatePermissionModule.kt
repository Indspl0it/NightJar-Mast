package dev.nightjar.mast.app.wiring.permissions

import android.content.Context
import android.content.pm.PackageManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Grants the phone state permission of the call state source at app start
 * ([PhoneStatePermissionGrant]).
 *
 * It runs once per process start, in the app-start scope on the I/O dispatcher, because the root
 * shell can wait for the root prompt. Without root nothing changes: the call source keeps
 * reporting the missing permission.
 */
@Module
@InstallIn(SingletonComponent::class)
object PhoneStatePermissionModule {
    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "phone_state_permissions"

    private const val TAG = "NightJarPhoneStatePerm"

    @Provides
    @IntoSet
    fun phoneStatePermissionTask(
        @ApplicationContext context: Context,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME

        // Before the capability wiring, so that the call source usually registers with the
        // permission already granted.
        override val order: Int = AppStartOrder.STORE - 1

        override fun start() {
            scope.launch(Dispatchers.IO) {
                val grant = PhoneStatePermissionGrant(
                    packageName = context.packageName,
                    isGranted = { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED },
                    shell = BridgeLauncher.SuShell(),
                )
                // Permission names and outcomes only. Nothing here identifies the user.
                NjLog.i(TAG, "Phone state permissions: ${grant.grantMissing()}")
            }
        }
    }
}
