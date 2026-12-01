package dev.nightjar.mast.app.wiring.policy

import android.content.Context
import android.os.SystemClock
import android.telephony.TelephonyManager
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.policy2.PolicyMergeLayer
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.PresetSource
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.store.api.PolicyDao
import java.util.Optional
import javax.inject.Provider
import javax.inject.Qualifier
import javax.inject.Singleton

/** The SIM slots that the policy engine keeps a state for. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class PolicySimSlots

/**
 * Provides the policy engine: the bundled presets, the policy state repository over the store, the
 * merge inputs.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class PolicyEngineWiringModule {

    @BindsOptionalOf
    abstract fun reconciler(): ReconcilerApi

    companion object {

        /** The most SIM slots the policy keeps a state for. */
        private const val MAX_SLOTS = 8

        @Provides
        @Singleton
        @PolicySimSlots
        fun simSlots(@ApplicationContext context: Context): List<SimSlot> {
            val count = try {
                context.getSystemService(TelephonyManager::class.java)?.activeModemCount ?: 1
            } catch (_: RuntimeException) {
                1
            }
            return (0 until count.coerceIn(1, MAX_SLOTS)).map(::SimSlot)
        }

        @Provides
        @Singleton
        fun presets(@ApplicationContext context: Context): PresetSource = AssetPresetSource { path ->
            context.assets.open(path).bufferedReader().use { it.readText() }
        }

        @Provides
        @Singleton
        fun policyClock(): PolicyClock = object : PolicyClock {
            override fun wallMs(): Long = System.currentTimeMillis()
            override fun elapsedNs(): Long = SystemClock.elapsedRealtimeNanos()
        }

        @Provides
        @Singleton
        fun repository(
            dao: PolicyDao,
            @PolicySimSlots slots: List<SimSlot>,
            bus: EventBus,
            clock: PolicyClock,
        ): PolicyStateRepository = PolicyStateRepository(DaoPolicyStateStore(dao, slots), bus, clock)

        @Provides
        @Singleton
        fun mergeInputs(
            @PolicySimSlots slots: List<SimSlot>,
            repository: PolicyStateRepository,
            clock: PolicyClock,
            registry: CapabilityRegistry,
            layer: Optional<PolicyMergeLayer>,
            features: Provider<FeatureDescriptorSource>,
        ): PolicyMergeInputsSource {
            val base = PolicyMergeInputsAssembler(
                slots = slots,
                repository = repository,
                clock = clock,
                availability = { registryStatuses(registry) },
                installLevels = { PolicyMergeInputsAssembler.levelsOf(registry.inputs.install.level) },
                // The merge judges each feature by its descriptor requirement, as the Protect screen does.
                requirements = {
                    try {
                        features.get().descriptors().associate { it.id to it.requires }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        // Without the descriptors the merge judges by the capabilities of the preset entries.
                        emptyMap()
                    }
                },
            )
            return if (layer.isPresent) layer.get().over(base) else base
        }

        internal fun registryStatuses(registry: CapabilityRegistry): Map<CapabilityId, AvailabilityStatus> =
            registry.availability.value.mapValues { it.value.status }
    }
}
