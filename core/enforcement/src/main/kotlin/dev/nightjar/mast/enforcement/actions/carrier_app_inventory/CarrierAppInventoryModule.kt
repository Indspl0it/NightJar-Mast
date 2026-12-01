package dev.nightjar.mast.enforcement.actions.carrier_app_inventory

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.enforcement.actions.support.ActionFiles
import dev.nightjar.mast.enforcement.actions.support.JsonActionMemoryStore
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Singleton

/**
 * Adds the carrier app inventory action. The app binds [CarrierAppDevice]; without it the action is
 * not supported. The UI reads the inventory from the same action instance.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class CarrierAppInventoryModule {
    @BindsOptionalOf
    abstract fun device(): CarrierAppDevice

    companion object {
        @Provides
        @Singleton
        fun action(
            @ApplicationContext context: Context,
            device: Optional<CarrierAppDevice>,
        ): CarrierAppInventoryAction = CarrierAppInventoryAction(
            device = device.orElse(null),
            memory = JsonActionMemoryStore(
                file = ActionFiles.file(context, "carrier-app-inventory.json"),
                serializer = CarrierAppMemory.serializer(),
                empty = CarrierAppMemory(),
                io = Dispatchers.IO,
                tag = "NjCarrierAppsMemory",
            ),
        )

        @Provides
        @IntoSet
        fun plugin(action: CarrierAppInventoryAction): ActionPlugin = action
    }
}
