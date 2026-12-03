package dev.nightjar.mast.ui.status.nav

import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.read.BaselineReader
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.core.api.ui.UiContribution
import dev.nightjar.mast.ui.status.check.vm.CheckMuteControl
import dev.nightjar.mast.ui.status.vm.StatusModemLogsSource

/** Adds the Status graph to the shell. */
@Module
@InstallIn(SingletonComponent::class)
object StatusGraphModule {
    @Provides
    @IntoSet
    fun graph(): FeatureGraph = StatusGraph()
}

/**
 * The inputs of the Status, Radio and Check screens. The sets may be empty. The read sources are optional
 * so the module also runs without the app graph (tests, previews); the app binds each of them.
 */
@Module
@InstallIn(SingletonComponent::class)
interface StatusInputs {
    @Multibinds
    fun stateSlots(): Set<StateSlotProvider>

    @Multibinds
    fun contributions(): Set<UiContribution>

    @BindsOptionalOf
    fun verdictFeed(): VerdictFeed

    @BindsOptionalOf
    fun timelineReader(): TimelineReader

    @BindsOptionalOf
    fun healthFeed(): HealthFeed

    @BindsOptionalOf
    fun radioLiveFeed(): RadioLiveFeed

    @BindsOptionalOf
    fun incidentReader(): IncidentReader

    @BindsOptionalOf
    fun towerReader(): TowerReader

    @BindsOptionalOf
    fun journalReadModel(): JournalReadModel

    @BindsOptionalOf
    fun checkDetailReader(): CheckDetailReader

    @BindsOptionalOf
    fun baselineReader(): BaselineReader

    @BindsOptionalOf
    fun featureDescriptorSource(): FeatureDescriptorSource

    /** Writes the mute of a check family. Without a binding the Check screen shows no mute row. */
    @BindsOptionalOf
    fun checkMuteControl(): CheckMuteControl

    /** The modem log state, for the encryption line of a SIM. Without it an unseen cipher reads as unknown. */
    @BindsOptionalOf
    fun statusModemLogsSource(): StatusModemLogsSource
}
