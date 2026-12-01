package dev.nightjar.mast.ui.surface.tile

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType

/** Test states of the surface. The default is a live, clear state at Guard on tier 1. */
internal fun surfaceState(
    shape: SurfaceShape = SurfaceShape.CIRCLE,
    verdict: Verdict? = null,
    level: Level? = Level.GUARD,
    tier: Tier? = Tier.T1,
    lockdown: Boolean = false,
    monitoring: Boolean? = true,
    health: MonitoringState? = MonitoringState.LIVE,
    subtitle: SurfaceSubtitle = SurfaceSubtitle.LEVEL_AND_TIER,
    sims: List<SurfaceSim> = listOf(
        SurfaceSim(SimSlot(0), NetType.NET_TYPE_NR_SA, verdict = null),
        SurfaceSim(SimSlot(1), NetType.NET_TYPE_LTE, verdict = null),
    ),
    checkedAtMillis: Long? = null,
): SurfaceProtection = SurfaceProtection(
    shape = shape,
    verdict = verdict,
    level = level,
    tier = tier,
    lockdown = lockdown,
    monitoring = monitoring,
    health = health,
    subtitle = subtitle,
    sims = sims,
    checkedAtMillis = checkedAtMillis,
)
