package dev.nightjar.mast.app.wiring.capability

import dev.nightjar.mast.app.wiring.oem.oplusItemsOf
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import dev.nightjar.mast.dal.registry.profile.OemValue
import dev.nightjar.mast.oem.oplus.keylog.KeyLogEventTranslator
import dev.nightjar.mast.oem.oplus.ext.OplusProfileFacts
import dev.nightjar.mast.oem.oplus.keylog.KeyLogTypes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

/**
 * The hook provider with the OPLUS key-log translation on its event stream.
 *
 * The hook sends each OPLUS key-log message raw. This provider turns key-log events into
 * normalized events with the type numbers of the device profile ([KeyLogEventTranslator]): the
 * fake-base-station type gives a blocked fake base station, the frequent-paging type gives
 * paging on the SIM that is not the data SIM, and other types give nothing. When the profile
 * does not name the OPLUS extension, the translator has no types, so every key-log message is
 * dropped and counted, and the core features do not change. Events of other sources pass
 * unchanged and in order. Every other provider call goes to [delegate].
 *
 * @param delegate The hook provider.
 * @param translator Gives the translator of the matched profile. Called once, at the first
 *   collection, because it reads the profile from the assets. A throw counts as a profile without
 *   key-log types.
 */
class KeyLogTranslatingProvider(
    private val delegate: ObservationProvider,
    translator: () -> KeyLogEventTranslator,
) : ObservationProvider by delegate {
    private val translatorOnce: KeyLogEventTranslator by lazy {
        try {
            translator()
        } catch (e: Exception) {
            KeyLogEventTranslator(KeyLogTypes.NONE)
        }
    }

    /** The translator in use. Reads the profile on the first call. For Health and tests. */
    val keyLogTranslator: KeyLogEventTranslator get() = translatorOnce

    override fun events(): Flow<NormalizedEvent> = flow {
        val keyLog = translatorOnce
        delegate.events().collect { event ->
            if (event.source == Source.SOURCE_OKL) {
                for (out in keyLog.translate(event)) emit(out)
            } else {
                emit(event)
            }
        }
    }

    companion object {
        /**
         * The key-log types of a profile with [oemExtension] and [oem] data. A profile that does
         * not name the OPLUS extension, or has no id map under the key-log item, gives
         * [KeyLogTypes.NONE].
         */
        fun keyLogTypesOf(oemExtension: String?, oem: Map<String, Map<String, OemValue>>?): KeyLogTypes =
            OplusProfileFacts.from(oemExtension, oplusItemsOf(oem)).keyLogTypes
    }
}
