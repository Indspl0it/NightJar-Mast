package dev.nightjar.mast.hook.plugins.oplus

/**
 * What the OPLUS plug-ins add to the module: the event backend that they report. The shared hook
 * code (`HookScope`, `HookEventRules`) holds no OEM name. The process that the plug-ins load into
 * and the makers that arm them come from the device profiles (`HookScopeData`), so a new OPLUS
 * brand needs only a profile file.
 */
internal object OplusScope {
    /**
     * The backend name of the events that the OPLUS plug-ins produce. It is the same text as the OPLUS
     * extension name in the device profile. The hook module cannot import the OEM module, so the app
     * side keeps one copy (`OplusExtension.VENDOR`) and this is the only other one.
     */
    const val BACKEND: String = "oplus"
}
