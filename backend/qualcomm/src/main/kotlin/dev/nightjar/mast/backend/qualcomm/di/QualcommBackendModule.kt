package dev.nightjar.mast.backend.qualcomm.di

import android.content.Context
import android.telephony.TelephonyManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.qualcomm.observe.FileQualcommEvidenceStore
import dev.nightjar.mast.backend.qualcomm.observe.QualcommObservationProvider
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import kotlinx.coroutines.CoroutineDispatcher
import java.io.File
import javax.inject.Singleton

/**
 * Contributes the Qualcomm observation provider to the set of observation providers. It uses the
 * one bridge client of the app, which the bridge client module provides. The capabilities that
 * bridge events proved are kept in one small file in the no-backup app storage, so they are not
 * copied to another phone.
 */
@Module
@InstallIn(SingletonComponent::class)
public object QualcommBackendModule {

    private const val EVIDENCE_FILE: String = "qualcomm_evidence.txt"

    @Provides
    @Singleton
    public fun provideQualcommObservationProvider(
        @ApplicationContext context: Context,
        client: BridgeClient,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ): QualcommObservationProvider = QualcommObservationProvider.create(
        client = client,
        ioDispatcher = ioDispatcher,
        defaultDispatcher = defaultDispatcher,
        evidence = FileQualcommEvidenceStore(File(context.noBackupFilesDir, EVIDENCE_FILE)),
        activeSlots = { slotsOf(context) },
    )

    /** The SIM slots of this phone: 0 up to the active modem count. Empty when the count cannot be read. */
    internal fun slotsOf(context: Context): Set<Int> = try {
        val count = context.getSystemService(TelephonyManager::class.java)?.activeModemCount ?: 0
        (0 until count.coerceIn(0, MAX_SLOTS)).toSet()
    } catch (e: RuntimeException) {
        emptySet()
    }

    private const val MAX_SLOTS: Int = 8

    @Provides
    @IntoSet
    public fun bindObservationProvider(provider: QualcommObservationProvider): ObservationProvider = provider
}
