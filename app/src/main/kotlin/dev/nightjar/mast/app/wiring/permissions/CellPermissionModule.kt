package dev.nightjar.mast.app.wiring.permissions

import android.content.Context
import android.content.pm.PackageManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bringup.BringUpWiringModule
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Grants the location permissions of the framework cell sources at app start
 * ([CellPermissionGrant]).
 *
 * It runs once per process start, in the app-start scope on the I/O dispatcher, because the root
 * shell can wait for the root prompt. The telephony collector of the framework backend sees the
 * new permissions by itself and registers its cell listener again, so nothing else needs a
 * restart. Without root nothing changes: the cells stay readable only while a NightJar screen is
 * open.
 */
@Module
@InstallIn(SingletonComponent::class)
object CellPermissionModule {
    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "cell_permissions"

    private const val TAG = "NightJarCellPerm"

    @Provides
    @IntoSet
    fun cellPermissionTask(
        @ApplicationContext context: Context,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME

        // Before the backends start, so that the first cell listeners usually register with the
        // permissions already granted.
        override val order: Int = BringUpWiringModule.PROVIDER_RUNNER_ORDER - 2

        override fun start() {
            scope.launch(Dispatchers.IO) {
                val grant = CellPermissionGrant(
                    packageName = context.packageName,
                    isGranted = { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED },
                    shell = BridgeLauncher.SuShell(),
                )
                // Permission names and outcomes only. Nothing here identifies the user.
                NjLog.i(TAG, "Cell source permissions: ${grant.grantMissing()}")
            }
        }
    }
}
