package dev.nightjar.mast.dal.registry.capability

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta

/** Shared inputs for the merge tests. Every ID is in the frozen catalog unless the name says otherwise. */
internal object MergeFixtures {
    val SERVING = CapabilityId("obs.cell.serving")
    val SIB_CONTENT = CapabilityId("obs.sib.content")
    val ROOT = CapabilityId("sys.root")
    val DISABLE_2G = CapabilityId("ctl.net_type.disable_2g")
    val CIPHER_REQUIRE = CapabilityId("ctl.cipher.require")

    /** A radio control that needs the boot module (install level L2). */
    val GPS_OVERLAY = CapabilityId("ctl.gps_conf.overlay")
    val FAKE_BS_EVENT = CapabilityId("oem.fakebs.blocked_event")
    val NTN_CELL = CapabilityId("future.ntn_cell")

    /** An OEM capability that the catalog does not list. */
    val VENDOR_ONLY = CapabilityId("oem.testmaker.extra_signal")

    /** A well-formed ID that is neither in the catalog nor an OEM capability. */
    val UNKNOWN_OBS = CapabilityId("obs.not_in_catalog")

    val CORE_RANGE: IntRange = CORE_API_LEVEL..CORE_API_LEVEL

    /** Everything installed and the hook loaded, so the install gate restricts nothing. */
    val FULL_INSTALL = InstallState(level = InstallLevel.L3, hookLoaded = true)

    fun avail(
        status: AvailabilityStatus,
        confidence: AvailabilityConfidence = AvailabilityConfidence.PROBED,
        reason: String? = null,
        level: InstallLevel? = null,
    ): Availability = Availability(
        status = status,
        reasonKey = reason ?: MergeReasons.defaultFor(status, level),
        requiredLevel = level,
        confidence = confidence,
    )

    fun meta(id: String, provides: Set<CapabilityId>, version: Int = 1, apiLevels: IntRange = CORE_RANGE): PluginMeta =
        PluginMeta(
            id = id,
            version = version,
            apiLevels = apiLevels,
            requires = emptySet(),
            provides = provides,
        )

    fun backend(
        id: String,
        vararg claims: Pair<CapabilityId, Availability>,
        version: Int = 1,
        apiLevels: IntRange = CORE_RANGE,
    ): ProviderInput = ProviderInput(
        meta = meta(id, claims.map { it.first }.toSet(), version, apiLevels),
        kind = ProviderKind.BACKEND,
        claims = claims.toMap(),
    )

    fun oem(
        id: String,
        vararg claims: Pair<CapabilityId, Availability>,
        provides: Set<CapabilityId> = claims.map { it.first }.toSet(),
        active: Boolean = true,
    ): ProviderInput = ProviderInput(
        meta = meta(id, provides),
        kind = ProviderKind.OEM_EXTENSION,
        claims = claims.toMap(),
        active = active,
    )

    fun profile(vararg declared: Pair<CapabilityId, Availability>): ProfileInput =
        ProfileInput(profileId = "test-phone", declared = declared.toMap())

    fun inputs(
        vararg providers: ProviderInput,
        profile: ProfileInput? = null,
        runtime: Map<CapabilityId, RuntimeProbe> = emptyMap(),
        install: InstallState = FULL_INSTALL,
    ): MergeInputs = MergeInputs(
        providers = providers.toList(),
        profile = profile,
        runtime = runtime,
        install = install,
    )
}
