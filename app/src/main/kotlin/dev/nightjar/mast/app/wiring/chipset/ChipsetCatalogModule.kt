package dev.nightjar.mast.app.wiring.chipset

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalogLoad
import dev.nightjar.mast.dal.registry.profile.AndroidAssetProfileSource
import javax.inject.Singleton

/**
 * The chipset families (`chipsets/<chipset>.json` assets, signed like the device profiles).
 *
 * The files load when the catalog is first used, not when the object graph is built, so the asset
 * reads stay off the start-up path. A file that cannot be used goes to the log, and its family is
 * then treated like an unknown phone.
 */
@Module
@InstallIn(SingletonComponent::class)
object ChipsetCatalogModule {

    @Provides
    @Singleton
    fun chipsetCatalog(@ApplicationContext context: Context): ChipsetCatalog = ChipsetCatalog.lazily {
        val load: ChipsetCatalogLoad = ChipsetCatalog.loadWithBundledKey(AndroidAssetProfileSource(context.assets))
        load.rejected.forEach { NjLog.w(TAG, "A chipset file was not used: $it", null) }
        load
    }

    private const val TAG = "NightJarProfile"
}
