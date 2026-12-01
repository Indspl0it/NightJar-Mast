package dev.nightjar.mast.app.wiring.carrierapps

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.bridge.BridgePackageEnable
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierAppDevice
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierAppInventoryAction
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierApps
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import kotlinx.coroutines.Dispatchers
import javax.inject.Singleton

/**
 * Binds the carrier app inventory to this phone: the device calls and the mechanism encoding. The
 * capability claim of the carrier privilege list is in the root helper wiring, next to the probe
 * that withdraws it when the binder method does not work.
 */
@Module
@InstallIn(SingletonComponent::class)
object CarrierAppsWiringModule {
    @Provides
    @Singleton
    fun device(
        @ApplicationContext context: Context,
        invoker: RootBinderInvoker,
        packages: LogUploadDevice,
        packageEnable: BridgePackageEnable,
    ): CarrierAppDevice = AndroidCarrierAppDevice(context, invoker, packages, Dispatchers.IO, packageEnable)

    @Provides
    @IntoMap
    @StringKey(CarrierAppInventoryAction.FEATURE_ID)
    fun encoding(): MechanismEncoding = MechanismEncoding { CarrierApps.encode(it) }
}
