package dev.nightjar.mast.app.strictmode

import android.app.Application
import android.os.Looper
import android.os.StrictMode
import android.os.strictmode.DiskReadViolation
import android.os.strictmode.DiskWriteViolation
import android.os.strictmode.NetworkViolation
import android.os.strictmode.Violation
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.security.NjLog
import java.util.concurrent.Executor

/**
 * StrictMode for debug builds only. The release build has no such code.
 *
 * - Thread policy: detect every violation and log it. Disk reads, disk writes and network work
 *   on the main thread stop the app (death), so a device run finds them at once. Only work that
 *   NightJar code starts stops the app: OEM framework code also reads files on the main thread
 *   (for example a scheduler hint when an activity changes), and NightJar cannot change it.
 * - App start is the exception: until the main thread is idle for the first time, those
 *   violations are only logged. The start-up graph still does disk work on the main thread; the
 *   log lines list each place so it can be moved, and the app stays usable meanwhile.
 * - VM policy: detect every violation and log it. No death: a leak in a library must not stop a
 *   test run.
 *
 * When the policy is set, it logs one line `armed` with the tag [TAG]. The device test needs that
 * line from the running process: without it, a run without StrictMode could read as a pass.
 */
object DebugStrictMode {
    /** The log tag of the "armed" line. */
    const val TAG: String = "NjStrictMode"

    /** The text of the line when the policy is set. */
    const val ARMED: String = "armed"

    /** The text of the line when disk and network violations start to stop the app (fatal mode only). */
    const val FATAL_FROM_NOW: String = "fatal from now"

    // Set on the main thread by the first idle handler and read on the main thread by the listener.
    @Volatile
    private var startupDone: Boolean = false

    /** Sets both policies. Call it on the main thread: the thread policy is per thread. */
    fun arm(application: Application) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Arm StrictMode on the main thread" }
        val main: Executor = application.mainExecutor
        Looper.getMainLooper().queue.addIdleHandler {
            startupDone = true
            NjLog.i(TAG, FATAL_FROM_NOW)
            false
        }
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectAll()
                .penaltyLog()
                .penaltyListener(main) { violation ->
                    if (startupDone && isFatal(violation) && fatalEnabled()) stop(violation)
                }
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectAll()
                .penaltyLog()
                .build(),
        )
        NjLog.i(TAG, ARMED)
    }

    /** The system property that turns on the fatal mode. The device test sets it; everyday use keeps it off. */
    const val FATAL_PROPERTY: String = "debug.nightjar.mast.strict_fatal"

    // A debug build on a personal phone must stay usable: violations are only logged unless the
    // property is "1". Read through reflection because SystemProperties is not public API.
    private fun fatalEnabled(): Boolean = try {
        val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        get.invoke(null, FATAL_PROPERTY) == "1"
    } catch (e: ReflectiveOperationException) {
        false
    }

    /** True for disk and network work on the main thread that NightJar code starts: these stop the app in fatal mode. */
    fun isFatal(violation: Violation): Boolean =
        (violation is DiskReadViolation || violation is DiskWriteViolation || violation is NetworkViolation) &&
            fromApp(violation.stackTrace)

    /** True when a frame of [stack] is NightJar code. This file is not counted. */
    fun fromApp(stack: Array<StackTraceElement>): Boolean =
        stack.any { it.className.startsWith(APP_PACKAGE) && !it.className.startsWith(SELF) }

    private const val APP_PACKAGE = "dev.nightjar."
    private val SELF: String = DebugStrictMode::class.java.name

    private fun stop(violation: Violation): Nothing =
        throw IllegalStateException("StrictMode: ${violation.javaClass.simpleName} on the main thread", violation)
}

/** Arms StrictMode as the first app-start task of a debug build. */
@Module
@InstallIn(SingletonComponent::class)
object DebugStrictModeModule {
    /** Before every other app-start task. The guard steps always run first, whatever the order. */
    const val ORDER: Int = 0

    @Provides
    @IntoSet
    fun strictModeTask(application: Application): AppStartTask = object : AppStartTask {
        override val name: String = "debug_strict_mode"
        override val order: Int = ORDER

        // App-start tasks run on a background thread, but the thread policy and the idle handler
        // belong to the main thread. Post the arming there.
        override fun start() {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                DebugStrictMode.arm(application)
            } else {
                application.mainExecutor.execute { DebugStrictMode.arm(application) }
            }
        }
    }
}
