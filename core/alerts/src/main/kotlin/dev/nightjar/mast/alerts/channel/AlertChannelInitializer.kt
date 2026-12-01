package dev.nightjar.mast.alerts.channel

import android.content.Context
import androidx.startup.Initializer

/** App Startup entry point. It creates the channels at the first start of the app. */
class AlertChannelInitializer : Initializer<Unit> {

    override fun create(context: Context) {
        ChannelRegistrar(SystemChannelSink(context.applicationContext)).registerAll()
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
