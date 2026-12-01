package dev.nightjar.mast.oem.oplus.ext

import dev.nightjar.mast.oem.oplus.keylog.KeyLogTypes
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NormalizedEvent

/**
 * The fields of one device profile that the OPLUS extension reads.
 *
 * @property oemExtension the `oem_extension` name of the profile, or null when it names none.
 * @property keyLogTypes the key-log type numbers from `oem.oplus.keylog_types`.
 * @property subsysMethods the `ISubsysRadio` method names from `oem.oplus.subsys_radio_methods`:
 *   the methods that work on this phone with a revert and a read-back, as research on the
 *   reference build showed. A RIL capability is served only when the profile lists every method
 *   it needs. Empty when the profile lists none.
 * @property sceneIds the scene numbers from `oem.oplus.subsys_scenes` (for example
 *   `ignore_23g_redirect`). Empty when the profile lists none.
 */
data class OplusProfileFacts(
    val oemExtension: String?,
    val keyLogTypes: KeyLogTypes,
    val subsysMethods: Set<String> = emptySet(),
    val sceneIds: Map<String, Long> = emptyMap(),
) {
    /** True when the profile names the OPLUS extension. */
    val isOplus: Boolean get() = oemExtension == OplusExtension.VENDOR

    companion object {
        /** The item with the key-log type numbers. */
        const val KEYLOG_TYPES_ITEM: String = "keylog_types"

        /** The item with the `ISubsysRadio` method names that work on the phone. */
        const val SUBSYS_METHODS_ITEM: String = "subsys_radio_methods"

        /** The item with the modem scene numbers by name. */
        const val SUBSYS_SCENES_ITEM: String = "subsys_scenes"

        /**
         * The one parser of the OPLUS fields of a device profile. [oemExtension] is the profile's
         * `oem_extension` name and [items] reads the items of its `oplus` OEM group. A profile that
         * does not name the OPLUS extension, or has no `oplus` group, gives facts with no key-log
         * type, no subsys method and no scene. An item of the wrong kind counts as absent.
         */
        fun from(oemExtension: String?, items: OplusProfileItems?): OplusProfileFacts {
            if (oemExtension != OplusExtension.VENDOR || items == null) return OplusProfileFacts(oemExtension, KeyLogTypes.NONE)
            return OplusProfileFacts(
                oemExtension = oemExtension,
                keyLogTypes = KeyLogTypes.fromProfile(items.ids(KEYLOG_TYPES_ITEM)),
                subsysMethods = items.texts(SUBSYS_METHODS_ITEM).orEmpty().toSet(),
                sceneIds = items.ids(SUBSYS_SCENES_ITEM).orEmpty(),
            )
        }
    }
}

/**
 * The items of the `oplus` OEM group of a device profile. The app reads them from the profile
 * model, so this module needs no profile type. An item that is absent, or of the other kind, gives
 * null.
 */
interface OplusProfileItems {
    /** The item [name] when it is a map of names to numbers, else null. */
    fun ids(name: String): Map<String, Long>?

    /** The item [name] when it is a list of texts, else null. */
    fun texts(name: String): List<String>?
}

/**
 * Gives the OPLUS fields of a device profile. The app binds it from the bundled profiles.
 * Without a binding the extension never activates.
 */
fun interface OplusProfileSource {
    /** The facts of the profile [profileId], or null when no such profile is known. */
    fun facts(profileId: String): OplusProfileFacts?
}

/**
 * Gives the events that the LSPosed hook sends from the OPLUS key-log hook (raw key-log messages
 * or events that the hook already normalized). The app binds it from the hook link. Without a
 * binding the key-log capabilities are unavailable.
 */
fun interface OplusHookEventSource {
    /** The hook events, in arrival order. */
    fun events(): Flow<NormalizedEvent>
}
