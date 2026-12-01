package dev.nightjar.mast.quality.control

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.service.control.BridgeControl
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.quality.ota.BuildOverride
import dev.nightjar.mast.quality.perf.AlertLatencyProbe
import java.util.Optional

/**
 * Declares the services that the control dump reads as optional. A service that no module binds
 * yet is absent, and the dump reports it as "not bound" instead of failing the graph.
 */
@Module
@InstallIn(SingletonComponent::class)
public abstract class ControlBindings {
    @BindsOptionalOf
    public abstract fun notifier(): Notifier

    @BindsOptionalOf
    public abstract fun eventBus(): EventBus

    @BindsOptionalOf
    public abstract fun bridgeControl(): BridgeControl

    @BindsOptionalOf
    public abstract fun capabilities(): CapabilityRegistry
}

/** What the control provider reads from the app graph. A provider cannot take injection. */
@EntryPoint
@InstallIn(SingletonComponent::class)
public interface ControlEntryPoint {

    public fun notifier(): Optional<Notifier>

    public fun eventBus(): Optional<EventBus>

    public fun bridgeControl(): Optional<BridgeControl>

    public fun alertProbe(): AlertLatencyProbe

    public fun buildOverride(): BuildOverride

    public fun capabilities(): Optional<CapabilityRegistry>
}
