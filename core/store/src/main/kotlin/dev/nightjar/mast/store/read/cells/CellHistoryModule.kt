package dev.nightjar.mast.store.read.cells

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.CellHistoryDao
import javax.inject.Singleton

/**
 * Provides the [CellHistoryRepository] with the system clock. It is a singleton, so
 * [CellHistoryRepository.invalidate] reaches every live paging source.
 */
@Module
@InstallIn(SingletonComponent::class)
object CellHistoryModule {
    @Provides
    @Singleton
    fun cellHistoryRepository(cells: CellHistoryDao): CellHistoryRepository =
        CellHistoryRepository(cells = cells, nowMs = System::currentTimeMillis)
}
