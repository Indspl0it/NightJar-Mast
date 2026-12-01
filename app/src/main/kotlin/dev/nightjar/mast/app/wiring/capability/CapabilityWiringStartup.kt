package dev.nightjar.mast.app.wiring.capability

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.atomic.AtomicBoolean

/** Gives the application class the capability wiring. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface CapabilityWiringEntryPoint {
    fun bridgeCapabilityWiring(): BridgeCapabilityWiring
}

/**
 * Starts the capability wiring at process start. The application class calls [start] from
 * `onCreate`, on the main thread.
 *
 * Each time the app comes to the foreground, the wiring checks root again when the last check
 * found no root. So a user who grants root in the root manager and comes back gets the bridge
 * capabilities without an app restart.
 */
object CapabilityWiringStartup {
    private val started = AtomicBoolean(false)

    /** Starts the wiring. A second call does nothing. Call it on the main thread. */
    fun start(application: Application) {
        if (!started.compareAndSet(false, true)) return
        val wiring = EntryPointAccessors
            .fromApplication(application, CapabilityWiringEntryPoint::class.java)
            .bridgeCapabilityWiring()
        wiring.start()
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    wiring.onForeground()
                }
            },
        )
    }
}
