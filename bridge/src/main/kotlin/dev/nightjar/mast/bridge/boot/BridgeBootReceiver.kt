package dev.nightjar.mast.bridge.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Brings monitoring up after the phone starts.
 *
 * Android starts the app process to deliver `BOOT_COMPLETED`, and the application class runs the
 * app-start tasks before this receiver is called. Those tasks read the monitoring setting and,
 * when monitoring is on, start the bridge launcher watchdog and the observation providers. So the
 * receiver has nothing to add: its job is to exist, so that the system starts the process once the
 * user has unlocked the phone, and the app does not wait for the user to open it.
 *
 * `BOOT_COMPLETED` comes after the first unlock, when the app storage that the monitoring setting
 * lives in can be read. Android lets only the system send it.
 */
public class BridgeBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Nothing to do: the process start already ran the app-start tasks.
    }
}
