package dev.nightjar.mast.ui.health.state.lsposed

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.provider.extra.HookState

/** What the LSPosed step of the access list says. */
enum class LsposedRowState { ACTIVE, STARTING, DEGRADED, NOT_ACTIVE }

/** The row state for [hook]. An unknown state (no channel, or a failure) reads as not active. */
fun lsposedRowState(hook: HookState?): LsposedRowState = when (hook) {
    HookState.ACTIVE -> LsposedRowState.ACTIVE
    HookState.LOADING -> LsposedRowState.STARTING
    HookState.DEGRADED -> LsposedRowState.DEGRADED
    HookState.ABSENT, null -> LsposedRowState.NOT_ACTIVE
}

/** The features the plug-in would add: descriptors at install level 3, by ID, without repeats. */
fun lsposedFeatures(descriptors: List<FeatureDescriptor>): List<FeatureDescriptor> = descriptors
    .filter { it.minInstallLevel == InstallLevel.L3 }
    .distinctBy { it.id }
    .sortedBy { it.id }
