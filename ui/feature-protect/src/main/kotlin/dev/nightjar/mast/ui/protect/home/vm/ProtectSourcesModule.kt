package dev.nightjar.mast.ui.protect.home.vm

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.ui.protect.shield.ShieldDriftHolds
import dev.nightjar.mast.ui.protect.shield.ShieldPartsNotAtValue
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHolds
import dev.nightjar.mast.ui.protect.shield.ShieldVoicePath

/**
 * The data sources of the Protect screens.
 *
 * The protection state, the feature descriptors and the policy engine come from other modules.
 * Until a module binds them, the optional bindings are empty and the screens show the honest
 * "not available yet" state. A change goes straight to the policy engine, and the screens show
 * the policy back.
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ProtectSourcesModule {
    @BindsOptionalOf
    abstract fun protectionStateReader(): ProtectionStateReader

    /** The modem log state, for the Encryption column of the allowed grid. Without it an unread value is a dash. */
    @BindsOptionalOf
    abstract fun protectModemLogsSource(): ProtectModemLogsSource

    @BindsOptionalOf
    abstract fun featureDescriptorSource(): FeatureDescriptorSource

    @BindsOptionalOf
    abstract fun policyEngine(): PolicyEngineApi

    @BindsOptionalOf
    abstract fun driftHolds(): ShieldDriftHolds

    @BindsOptionalOf
    abstract fun voicePath(): ShieldVoicePath

    @BindsOptionalOf
    abstract fun voiceHolds(): ShieldVoiceHolds

    /** The parts of a group setting that do not have their value, so a sheet can say that it is partly on. */
    @BindsOptionalOf
    abstract fun partsNotAtValue(): ShieldPartsNotAtValue

    @BindsOptionalOf
    abstract fun applyOutcome(): ProtectApplyOutcomeSource

    @BindsOptionalOf
    abstract fun journalReadModel(): JournalReadModel

    @BindsOptionalOf
    abstract fun restartActions(): RestartActions

    /** The modem restarts, so a shield sheet knows when a change that waits for a modem restart has taken effect. */
    @BindsOptionalOf
    abstract fun healthFeed(): HealthFeed

    @BindsOptionalOf
    abstract fun reconciler(): ReconcilerApi

    @BindsOptionalOf
    abstract fun towerReader(): TowerReader

    @BindsOptionalOf
    abstract fun radioLiveFeed(): RadioLiveFeed

    @BindsOptionalOf
    abstract fun callContext(): CallContext

    @BindsOptionalOf
    abstract fun checkDetailReader(): CheckDetailReader

    @BindsOptionalOf
    abstract fun verdictFeed(): VerdictFeed

    @BindsOptionalOf
    abstract fun stockSnapshotFeed(): StockSnapshotFeed

    @BindsOptionalOf
    abstract fun wifiCountsFeed(): dev.nightjar.mast.ui.protect.rules.wifi.WifiCountsFeed
}
