package dev.nightjar.mast.app.wiring.power

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.app.wiring.uninstall.ShellRevertMirror
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Provider

/** Declares the set of OEM steps, so a build without any OEM step still has an empty set. */
@Module
@InstallIn(SingletonComponent::class)
abstract class BackgroundExemptionSteps {
    @Multibinds
    abstract fun steps(): Set<BackgroundExemptionStep>
}

/**
 * Runs the background exemption ([BackgroundExemption]) once per process start, in the app-start
 * scope on the I/O dispatcher, because the root shell can wait for the root prompt. Without root
 * nothing changes and the log says so.
 */
@Module
@InstallIn(SingletonComponent::class)
object BackgroundExemptionModule {
    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "background_exemption"

    private const val TAG = "NightJarPower"

    @Provides
    @IntoSet
    fun backgroundExemptionTask(
        @ApplicationContext context: Context,
        steps: Provider<Set<@JvmSuppressWildcards BackgroundExemptionStep>>,
        mirror: Provider<ShellRevertMirror>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME

        // Early: the sooner the app is exempt, the sooner the freezer leaves it alone.
        override val order: Int = AppStartOrder.CAPABILITY_WIRING - 1

        override fun start() {
            scope.launch(Dispatchers.IO) {
                val ordered = steps.get().sortedBy { it.name }
                val exemption = BackgroundExemption(
                    packageName = context.packageName,
                    steps = ordered,
                    shell = BridgeLauncher.SuShell(),
                )
                // Result keys and states only. Nothing here identifies the user.
                val results = exemption.apply()
                NjLog.i(TAG, "Background exemption: $results")
                // A step changed a value: tell the bridge the old one, so an uninstall puts it back.
                for (step in ordered) {
                    val replaced = try {
                        step.replacedValue(context.packageName, results)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        null
                    } ?: continue
                    mirror.get().oemSettingChanging(
                        ShellRevertMirror.oemTarget(replaced.kind, context.packageName),
                        replaced.value,
                    )
                }
            }
        }
    }
}
