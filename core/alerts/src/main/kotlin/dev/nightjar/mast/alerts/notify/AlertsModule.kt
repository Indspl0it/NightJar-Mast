package dev.nightjar.mast.alerts.notify

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.alerts.system.SelfAlertGate
import dev.nightjar.mast.alerts.system.SystemNoticeSink
import dev.nightjar.mast.alerts.system.SystemNotices
import dev.nightjar.mast.core.api.service.control.Notifier
import java.util.Optional
import javax.inject.Singleton

/** Provides the notification side of the app: the incident [Notifier] and the [SystemNotices]. */
@Module
@InstallIn(SingletonComponent::class)
object AlertsModule {

    @Provides
    @Singleton
    fun noticeSink(@ApplicationContext context: Context): NoticeSink = SystemNoticeSink(context)

    @Provides
    @Singleton
    fun notifier(
        @ApplicationContext context: Context,
        sink: NoticeSink,
    ): Notifier = AlertNotifier(context, sink)

    @Provides
    @Singleton
    fun systemNotices(
        @ApplicationContext context: Context,
        sink: NoticeSink,
        gate: Optional<SelfAlertGate>,
    ): SystemNotices = SystemNotices(
        context = context,
        sink = sink,
        wallClockMs = System::currentTimeMillis,
        smallIcon = R.drawable.nj_alert_small_icon,
        gate = gate.orElse(SelfAlertGate.ALLOW_ALL),
    )
}

/** The user's switches for the alerts about NightJar itself. The app binds it; without it every alert posts. */
@Module
@InstallIn(SingletonComponent::class)
abstract class SelfAlertGateModule {
    @BindsOptionalOf
    abstract fun selfAlertGate(): SelfAlertGate
}
