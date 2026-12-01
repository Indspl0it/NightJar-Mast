package dev.nightjar.mast.ui.map.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * A number that changes at each minute change of the clock, while the screen is shown. A text that
 * counts minutes (for example the age of the last fix) reads it, so the text moves on without a
 * timer: the system sends the time tick itself. The receiver exists only while the screen is
 * resumed, so a hidden screen costs nothing.
 */
@Composable
fun rememberMinuteTick(): State<Int> {
    val context = LocalContext.current
    val tick = remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                tick.intValue++
            }
        }
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_TIME_TICK))
        // The minute may have changed while the screen was away.
        tick.intValue++
        onPauseOrDispose { context.unregisterReceiver(receiver) }
    }
    return tick
}
