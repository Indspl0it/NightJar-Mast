package dev.nightjar.mast.recorder.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** Tells whether the screen is on. The samplers use it to choose their rate. */
interface ScreenStateSource {
    /** True while the screen is on (the phone is interactive). */
    val screenOn: StateFlow<Boolean>
}

/**
 * The screen state from [PowerManager.isInteractive] and the screen-on and screen-off broadcasts.
 *
 * When the state cannot be read, it reads as "on". The samplers then use their higher rate, so an
 * unknown state never loses data.
 */
class AndroidScreenStateSource(private val context: Context) : ScreenStateSource, AutoCloseable {
    private val power: PowerManager? = context.getSystemService(PowerManager::class.java)
    private val state = MutableStateFlow(readInteractive() ?: true)
    private val registered = AtomicBoolean(false)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            screenOnFor(intent?.action)?.let { state.value = it }
        }
    }

    override val screenOn: StateFlow<Boolean> = state.asStateFlow()

    /** Starts to follow the screen broadcasts. Returns false when it already follows them. */
    fun start(): Boolean {
        if (!registered.compareAndSet(false, true)) return false
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        try {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } catch (e: SecurityException) {
            registered.set(false)
            return false
        }
        // A change between the first read and the registration is not lost.
        readInteractive()?.let { state.value = it }
        return true
    }

    /** Stops following the screen broadcasts. The last state stays. */
    override fun close() {
        if (!registered.compareAndSet(true, false)) return
        try {
            context.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            // The receiver was not registered. Nothing to undo.
        }
    }

    private fun readInteractive(): Boolean? = try {
        power?.isInteractive
    } catch (e: SecurityException) {
        null
    }

    companion object {
        /** The screen state that the broadcast [action] reports, or null for any other action. */
        fun screenOnFor(action: String?): Boolean? = when (action) {
            Intent.ACTION_SCREEN_ON -> true
            Intent.ACTION_SCREEN_OFF -> false
            else -> null
        }
    }
}
