package dev.nightjar.mast.backend.aosp.sim

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.dal.api.provider.SimProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import java.util.Optional
import javax.inject.Singleton

/**
 * Binds the framework [SimProvider]. The provider starts its reads when it is first built, in a
 * process-long scope, so its slots follow the phone from then on. The app binds [IccidHasher] to
 * the keyed identifier hash.
 */
@Module
@InstallIn(SingletonComponent::class)
object AospSimModule {
    private const val TAG = "NightJarSim"

    @Provides
    @Singleton
    fun aospSimProvider(
        @ApplicationContext context: Context,
        hasher: IccidHasher,
        rootReader: Optional<SimInfoRootReader>,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ): AospSimProvider = AospSimProvider.create(context, hasher, ioDispatcher, rootReader.orElse(null))
        .also { it.start(scope(defaultDispatcher)) }

    @Provides
    fun simProvider(provider: AospSimProvider): SimProvider = provider

    /** A process-long scope. A failed read job is logged and never stops the app. */
    private fun scope(dispatcher: CoroutineDispatcher): CoroutineScope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, error ->
            NjLog.e(TAG, "The SIM provider read job failed.", error)
        },
    )
}
