package dev.nightjar.mast.app.wiring.debughooks

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.service.control.Notifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.NormalizedEvent

/**
 * Wraps the incident notifier. Only debug builds bind one: the alert latency probe of the
 * performance test. A release build has none, and the notifier is used as it is.
 */
fun interface NotifierDecorator {
    /** The notifier to use in place of [notifier]. */
    fun decorate(notifier: Notifier): Notifier
}

/**
 * Replaces the build fingerprint and the modem build ID that the update check reads. Only debug
 * builds bind one: the update tests use it to show the app a system update without a real one.
 * A release build has none and reads the real values.
 */
interface BuildValueOverride {
    /** The fingerprint to use, given the [real] one. */
    fun fingerprint(real: String?): String?

    /** The modem build ID to use, given the [real] one. */
    fun extBuildId(real: String?): String?
}

/** Declares the debug hooks as optional, so a release build needs none. */
@Module
@InstallIn(SingletonComponent::class)
abstract class DebugHooksModule {
    @BindsOptionalOf
    abstract fun notifierDecorator(): NotifierDecorator

    @BindsOptionalOf
    abstract fun buildValueOverride(): BuildValueOverride
}

/** Helpers that apply the optional debug hooks. */
object DebugHooks {
    /** [notifier] wrapped by [decorator], or [notifier] when there is none or the wrap fails. */
    fun decorate(notifier: Notifier, decorator: NotifierDecorator?): Notifier {
        if (decorator == null) return notifier
        return try {
            decorator.decorate(notifier)
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            // A debug hook must never stop the alerts.
            notifier
        }
    }

    /**
     * [bus] with the modem build ID of each modem build event replaced by [override], or [bus]
     * when there is no override. Only the events read from the bus change; publishing is as it is.
     */
    fun buildOverrideBus(bus: EventBus, override: BuildValueOverride?): EventBus {
        if (override == null) return bus
        return object : EventBus by bus {
            override fun events(filter: EventFilter): Flow<NormalizedEvent> =
                bus.events(filter).map { event -> overrideBuild(event, override) }
        }
    }

    /** [event] with its modem build ID replaced by [override]. Other events stay as they are. */
    fun overrideBuild(event: NormalizedEvent, override: BuildValueOverride): NormalizedEvent {
        val info = event.modem_build_info ?: return event
        val replaced = try {
            override.extBuildId(info.ext_build_id)
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            return event
        } ?: return event
        if (replaced == info.ext_build_id) return event
        return event.copy(modem_build_info = info.copy(ext_build_id = replaced))
    }
}
