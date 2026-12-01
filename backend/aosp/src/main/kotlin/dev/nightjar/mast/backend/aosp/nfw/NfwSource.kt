package dev.nightjar.mast.backend.aosp.nfw

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * A framework source of non-framework location deliveries.
 */
public interface NfwSource {
    /** Asks the framework whether it gives these deliveries to this app. */
    public suspend fun probe(): HookFreeAccess

    /** The deliveries in the order the framework reports them. */
    public fun notifications(): Flow<NfwNotification>
}

/**
 * The framework source on stock Android.
 *
 * Android reports non-framework location deliveries only to the location service inside the
 * system server, through the GNSS visibility control callback. The service accepts one callback
 * client, and no public or system API forwards the deliveries to apps. Root does not change
 * this, because the app cannot register a second callback without hooks. So the probe reports
 * [HookFreeAccess.NOT_EXPOSED] and the LSPosed module supplies these events.
 */
public class FrameworkNfwSource : NfwSource {
    override suspend fun probe(): HookFreeAccess = HookFreeAccess.NOT_EXPOSED

    override fun notifications(): Flow<NfwNotification> = emptyFlow()
}
