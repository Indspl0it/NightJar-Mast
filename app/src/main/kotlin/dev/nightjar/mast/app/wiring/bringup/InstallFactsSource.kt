package dev.nightjar.mast.app.wiring.bringup

import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.bridge.module.ModuleFolders
import dev.nightjar.mast.hook.host.HookProcessInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** The shared install flows. [moduleActive] is the boot module alone, [facts] adds the hook. */
class SharedInstallFacts(val moduleActive: Flow<Boolean>, val facts: Flow<InstallFacts>)

/**
 * The install facts of the phone, for the install level of the capability registry:
 * - Boot module: read with the root shell at start and again at each [ResumeSignal] event (the
 *   app comes to the foreground after the user changed the module in the root manager, the phone
 *   unlocks, the bridge session comes up). No timer runs. A read that fails or throws counts as no
 *   module, so a missing root never reads as an installed module.
 * - Hook: loaded while the phone process of the LSPosed hook is linked to the app and sent a
 *   manifest with at least one hook.
 */
object InstallFactsSource {
    /** The facts, then each change. */
    fun facts(
        moduleActive: () -> Boolean,
        hookProcesses: Flow<List<HookProcessInfo>>,
        resume: ResumeSignal,
        io: CoroutineDispatcher = Dispatchers.IO,
    ): Flow<InstallFacts> {
        return facts(moduleActiveFlow(moduleActive, resume, io), hookProcesses)
    }

    /** The facts from a module flow that exists already (see [SharedInstallFacts]) and the hook processes. */
    fun facts(module: Flow<Boolean>, hookProcesses: Flow<List<HookProcessInfo>>): Flow<InstallFacts> {
        val hook = hookProcesses.map(::hookLoaded).distinctUntilChanged()
        return combine(module, hook) { m, h -> InstallFacts(moduleActive = m, hookLoaded = h) }.distinctUntilChanged()
    }

    /**
     * The one shared source of the install facts: the module folders are read once for the whole
     * process (at the first collection and at each [ResumeSignal] event), however many parts collect
     * them. The flows keep their last value for late collectors and never stop while the process lives.
     */
    fun shared(
        moduleActive: () -> Boolean,
        hookProcesses: Flow<List<HookProcessInfo>>,
        resume: ResumeSignal,
        scope: CoroutineScope,
        io: CoroutineDispatcher = Dispatchers.IO,
    ): SharedInstallFacts {
        val module = moduleActiveFlow(moduleActive, resume, io)
            .shareIn(scope, SharingStarted.Lazily, replay = 1)
        return SharedInstallFacts(module, facts(module, hookProcesses))
    }

    /**
     * Whether the boot module is active: read at start and again at each [ResumeSignal] event. The
     * generation is a state flow, so its first value reads the module at start. A read that
     * throws counts as no module.
     */
    fun moduleActiveFlow(
        moduleActive: () -> Boolean,
        resume: ResumeSignal,
        io: CoroutineDispatcher = Dispatchers.IO,
    ): Flow<Boolean> = resume.generation.map {
        try {
            withContext(io) { moduleActive() }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            false
        }
    }.distinctUntilChanged()

    /** True when [folders] show an active boot module: present, not turned off, not marked for removal. */
    fun moduleActive(folders: ModuleFolders?): Boolean =
        folders?.active != null && !folders.disabled && !folders.removeMarked

    /** True when the phone process is linked and sent at least one hook. */
    fun hookLoaded(processes: List<HookProcessInfo>): Boolean =
        processes.any { it.processName == HookHubLink.PHONE_PROCESS && it.hookIds.isNotEmpty() }
}
