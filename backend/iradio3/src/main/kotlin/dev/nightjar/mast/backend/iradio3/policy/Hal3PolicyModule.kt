package dev.nightjar.mast.backend.iradio3.policy

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import javax.inject.Singleton

/**
 * Provides the one radio interface 3.0 radio-policy object of the app.
 */
@Module
@InstallIn(SingletonComponent::class)
public object Hal3PolicyModule {
    @Provides
    @Singleton
    public fun provideHal3RadioPolicy(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): Hal3RadioPolicy = Hal3RadioPolicy(TelephonyHal3PolicySurface(context), ioDispatcher)
}
