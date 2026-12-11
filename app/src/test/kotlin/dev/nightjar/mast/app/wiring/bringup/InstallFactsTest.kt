package dev.nightjar.mast.app.wiring.bringup

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.bridge.module.ModuleFolders
import dev.nightjar.mast.bridge.module.ModuleVersion
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.hook.host.HookProcessInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InstallFactsTest {
    private fun process(name: String, hooks: List<String>) = HookProcessInfo(
        uid = 1001,
        processName = name,
        peerPackage = "com.example.phone",
        hookIds = hooks,
        eventsAccepted = 0,
        droppedByHook = 0,
        sequenceGaps = 0,
        eventsRefused = 0,
    )

    @Test
    fun theLevelGrowsWithModuleAndHook() {
        val none = InstallFacts.NONE
        val module = InstallFacts(moduleActive = true, hookLoaded = false)
        val both = InstallFacts(moduleActive = true, hookLoaded = true)
        val hookOnly = InstallFacts(moduleActive = false, hookLoaded = true)

        assertThat(ProviderRunner.installStateFor(RootCheck.GRANTED, none).level).isEqualTo(InstallLevel.L1)
        assertThat(ProviderRunner.installStateFor(RootCheck.GRANTED, module).level).isEqualTo(InstallLevel.L2)
        assertThat(ProviderRunner.installStateFor(RootCheck.GRANTED, both).level).isEqualTo(InstallLevel.L3)
        val hook = ProviderRunner.installStateFor(RootCheck.GRANTED, hookOnly)
        assertThat(hook.level).isEqualTo(InstallLevel.L1)
        assertThat(hook.hookLoaded).isTrue()
        assertThat(ProviderRunner.installStateFor(RootCheck.UNKNOWN, both).level).isNull()
    }

    @Test
    fun onlyAnActiveModuleCounts() {
        val version = ModuleVersion(1, "1.0")
        assertThat(InstallFactsSource.moduleActive(null)).isFalse()
        assertThat(InstallFactsSource.moduleActive(ModuleFolders(version, null, removeMarked = false, disabled = false))).isTrue()
        assertThat(InstallFactsSource.moduleActive(ModuleFolders(version, null, removeMarked = false, disabled = true))).isFalse()
        assertThat(InstallFactsSource.moduleActive(ModuleFolders(version, null, removeMarked = true, disabled = false))).isFalse()
        assertThat(InstallFactsSource.moduleActive(ModuleFolders(null, version, removeMarked = false, disabled = false))).isFalse()
    }

    @Test
    fun theHookCountsOnlyThePhoneProcessWithHooks() {
        assertThat(InstallFactsSource.hookLoaded(emptyList())).isFalse()
        assertThat(InstallFactsSource.hookLoaded(listOf(process("com.android.phone", emptyList())))).isFalse()
        assertThat(InstallFactsSource.hookLoaded(listOf(process("system_server", listOf("a"))))).isFalse()
        assertThat(InstallFactsSource.hookLoaded(listOf(process("com.android.phone", listOf("a"))))).isTrue()
    }

    @Test
    fun factsFollowTheHookAndAFailedModuleReadCountsAsNone() = runTest {
        val processes = MutableStateFlow<List<HookProcessInfo>>(emptyList())
        val facts = InstallFactsSource.facts(
            moduleActive = { error("no root") },
            hookProcesses = processes,
            resume = ResumeSignal(),
            io = StandardTestDispatcher(testScheduler),
        )
        facts.test {
            assertThat(awaitItem()).isEqualTo(InstallFacts.NONE)
            processes.value = listOf(process("com.android.phone", listOf("a")))
            assertThat(awaitItem()).isEqualTo(InstallFacts(moduleActive = false, hookLoaded = true))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theModuleIsReadAgainOnlyAtAResumeEvent() = runTest {
        var active = false
        var reads = 0
        val resume = ResumeSignal()
        val facts = InstallFactsSource.facts(
            moduleActive = { reads++; active },
            hookProcesses = MutableStateFlow(emptyList()),
            resume = resume,
            io = StandardTestDispatcher(testScheduler),
        )
        facts.test {
            assertThat(awaitItem()).isEqualTo(InstallFacts.NONE)
            assertThat(reads).isEqualTo(1)
            // Time alone never reads the module again.
            testScheduler.advanceTimeBy(3_600_000L)
            testScheduler.runCurrent()
            assertThat(reads).isEqualTo(1)

            active = true
            resume.fire()
            assertThat(awaitItem()).isEqualTo(InstallFacts(moduleActive = true, hookLoaded = false))
            assertThat(reads).isEqualTo(2)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theSharedFactsReadTheModuleOnceForAllCollectorsAtStartAndAtEachResume() = runTest {
        var reads = 0
        val resume = ResumeSignal()
        val shared = InstallFactsSource.shared(
            moduleActive = { reads++; true },
            hookProcesses = MutableStateFlow(emptyList()),
            resume = resume,
            scope = backgroundScope,
            io = StandardTestDispatcher(testScheduler),
        )
        shared.moduleActive.test {
            shared.facts.test {
                assertThat(awaitItem()).isEqualTo(InstallFacts(moduleActive = true, hookLoaded = false))
                cancelAndIgnoreRemainingEvents()
            }
            assertThat(awaitItem()).isTrue()
            // The bridge keeper, the provider runner and the health sources read the module once.
            assertThat(reads).isEqualTo(1)

            resume.fire()
            testScheduler.runCurrent()
            assertThat(reads).isEqualTo(2)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
