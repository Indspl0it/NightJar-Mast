package dev.nightjar.mast.app.wiring.store

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.store.db.StoreHealthMonitor
import dev.nightjar.mast.store.wipe.SecureWiper
import dev.nightjar.mast.store.wipe.WipeResult
import dev.nightjar.mast.ui.health.state.storekey.StartFreshOutcome
import dev.nightjar.mast.ui.health.state.storekey.StoreStartFresh
import kotlinx.coroutines.flow.Flow
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/** Ends this process and opens the app again in a new process. */
fun interface AppRelauncher {
    /** Does not return in the app: the process ends. */
    fun relaunch()
}

/**
 * Opens the launcher activity in a new task, then ends the process. The activity start is queued
 * in the system before the process ends, so the system starts a new process for it at once. The
 * new process builds every store object again: it makes new keys at the first secret read, and
 * the bridge client connects at its start, with no wait.
 *
 * The user tapped "Start fresh" on a visible screen, so the app may start an activity. When the
 * start fails, the process still ends, and the next app open starts fresh.
 */
internal class AndroidAppRelauncher(private val context: Context) : AppRelauncher {
    override fun relaunch() {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val component = launch?.component
        if (component != null) {
            try {
                context.startActivity(Intent.makeRestartActivityTask(component))
            } catch (e: ActivityNotFoundException) {
                NjLog.w(TAG, "Start fresh: the launcher activity did not start", e)
            } catch (e: SecurityException) {
                NjLog.w(TAG, "Start fresh: the launcher activity did not start", e)
            }
        }
        NjLog.i(TAG, "Start fresh: the process ends now and the app starts again")
        Runtime.getRuntime().exit(0)
    }

    private companion object {
        const val TAG = "StoreStartFresh"
    }
}

/**
 * "Start fresh" of the Health screen, over the store. It runs [SecureWiper.startFresh] and, when
 * everything was removed, ends the process through [relauncher]. The database is closed and the
 * keys are gone at that point, so this process cannot go on.
 */
internal class AppStoreStartFresh(
    override val keyLost: Flow<Boolean>,
    private val wipe: suspend () -> WipeResult,
    private val relauncher: AppRelauncher,
) : StoreStartFresh {

    override suspend fun startFresh(): StartFreshOutcome {
        val result = try {
            wipe()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "Start fresh failed", e)
            return StartFreshOutcome.FAILED
        }
        return when (result) {
            is WipeResult.RemovedAll -> {
                NjLog.i(TAG, "Start fresh removed the data: keys gone ${result.keysDestroyed}, leftovers ${result.leftoverFiles}")
                relauncher.relaunch()
                StartFreshOutcome.RESTARTING
            }
            WipeResult.NotAuthorized -> StartFreshOutcome.NOT_AUTHORIZED
            WipeResult.KeyNotLost -> StartFreshOutcome.NOT_NEEDED
            WipeResult.AlreadyRunning -> StartFreshOutcome.BUSY
            is WipeResult.Failed,
            is WipeResult.Done,
            WipeResult.EnforcementActive,
            WipeResult.IncidentOpen,
            WipeResult.IncidentNotFound,
            -> StartFreshOutcome.FAILED
        }
    }

    private companion object {
        const val TAG = "StoreStartFresh"
    }
}

/** Binds "start fresh" of the Health screen to the store. */
@Module
@InstallIn(SingletonComponent::class)
object StoreStartFreshModule {
    @Provides
    @Singleton
    fun storeStartFresh(
        @ApplicationContext context: Context,
        health: StoreHealthMonitor,
        wiper: Provider<SecureWiper>,
    ): StoreStartFresh = AppStoreStartFresh(
        keyLost = health.storeKeyLost,
        wipe = { wiper.get().startFresh() },
        relauncher = AndroidAppRelauncher(context),
    )
}
