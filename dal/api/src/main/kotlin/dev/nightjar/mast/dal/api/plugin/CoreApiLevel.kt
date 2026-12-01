package dev.nightjar.mast.dal.api.plugin

/**
 * The level of the core plug-in API that this build provides.
 *
 * It lives in the device layer API so that providers and core plug-ins share one value.
 * A plug-in states the levels it supports in [PluginMeta.apiLevels]. The registry refuses a plug-in
 * whose range does not contain this level and reports it on the Health screen.
 * Increase this value only when a frozen interface changes in a way that breaks existing plug-ins.
 *
 * @since apiLevel 1
 */
public const val CORE_API_LEVEL: Int = 1
