package dev.nightjar.mast.ui.protect.rules.places

import android.content.Context
import android.content.res.AssetManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.model.policy.Level
import java.io.IOException
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/** The area that a city place covers. */
sealed interface CityArea {
    /** The boundary of the city from the downloaded map data. */
    data object Boundary : CityArea

    /** A circle around the city centre. */
    data class Radius(val metres: Int) : CityArea
}

/**
 * What the user chose in the city search.
 *
 * @property city The city.
 * @property level The level that applies inside the city.
 * @property area The area of the place.
 */
data class CityPlaceRequest(val city: City, val level: Level, val area: CityArea)

/**
 * Saves a city as a place. The app binds it to the place store of the place trigger. The place trigger
 * reads the same store, so the place applies at the next location fix.
 */
interface CityPlaceWriter {
    /** True when the downloaded map data has the boundary of [city]. */
    suspend fun hasBoundary(city: City): Boolean

    /**
     * Saves the city as a place named after the city. A boundary that is gone gives
     * [PlaceAddResult.NoBoundary], and nothing is saved.
     *
     * @throws java.io.IOException when the place cannot be stored.
     */
    suspend fun add(request: CityPlaceRequest): PlaceAddResult
}

/** The offline city list. */
interface CityCatalog {
    /**
     * The list of cities. It is read once and kept.
     *
     * @throws java.io.IOException when the list cannot be read.
     */
    suspend fun index(): CityIndex
}

/**
 * [CityCatalog] on the list in the app assets, `cities.tsv`. The first call starts one read that every
 * caller shares; a caller that stops waiting does not stop the read. A read that failed is dropped, so
 * the next request (the user opens the search again) reads again.
 */
class AssetCityCatalog(
    private val assets: AssetManager,
    io: CoroutineDispatcher = Dispatchers.IO,
) : CityCatalog {
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val lock = Any()
    private var pending: Deferred<CityIndex>? = null

    override suspend fun index(): CityIndex {
        val read = synchronized(lock) { pending ?: scope.async { load() }.also { pending = it } }
        try {
            return read.await()
        } catch (e: IOException) {
            synchronized(lock) { if (pending === read) pending = null }
            throw e
        }
    }

    private fun load(): CityIndex {
        val text = try {
            assets.open(ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: IOException) {
            throw IOException("The city list cannot be read.", e)
        }
        return CityIndex.parse(text)
    }

    private companion object {
        const val ASSET = "cities.tsv"
    }
}

/** Binds the offline city list to the assets of the app. */
@Module
@InstallIn(SingletonComponent::class)
internal object CityCatalogModule {
    @Provides
    @Singleton
    fun cityCatalog(@ApplicationContext context: Context): CityCatalog = AssetCityCatalog(context.assets)
}
