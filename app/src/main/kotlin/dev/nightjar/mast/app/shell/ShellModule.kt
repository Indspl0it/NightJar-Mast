package dev.nightjar.mast.app.shell

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.service.control.EnforcementControl

/**
 * Declares the optional sources of the shell. Until a module binds a source, the shell runs
 * without it: no badge without the incident reader, and no monitoring strip without the health
 * feed. [ShellViewModel] takes both as lazy handles. The journal reader and the enforcement control stay optional for other screens.
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ShellModule {
    @BindsOptionalOf
    abstract fun incidentReader(): IncidentReader

    @BindsOptionalOf
    abstract fun healthFeed(): HealthFeed

    @BindsOptionalOf
    abstract fun journalReader(): JournalReader

    @BindsOptionalOf
    abstract fun enforcementControl(): EnforcementControl
}
