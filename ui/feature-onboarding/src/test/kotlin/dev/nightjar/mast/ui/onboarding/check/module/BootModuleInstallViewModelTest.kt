package dev.nightjar.mast.ui.onboarding.check.module

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class BootModuleInstallViewModelTest {
    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun withoutAnInstallerNothingRuns() = runTest {
        val vm = BootModuleInstallViewModel(null)
        assertEquals(ModuleInstallUiState.NotAvailable, vm.uiState.value)
        vm.install()
        assertEquals(ModuleInstallUiState.NotAvailable, vm.uiState.value)
    }

    @Test
    fun aSuccessShowsInstalledAndASecondTapDoesNothing() = runTest {
        var calls = 0
        val gate = CompletableDeferred<ModuleInstallResult>()
        val vm = BootModuleInstallViewModel(
            BootModuleInstaller {
                calls++
                gate.await()
            },
        )
        vm.install()
        assertEquals(ModuleInstallUiState.Working, vm.uiState.value)
        vm.install()
        gate.complete(ModuleInstallResult.Installed(restartNeeded = true))
        assertEquals(ModuleInstallUiState.Installed(true), vm.uiState.value)
        vm.install()
        assertEquals(1, calls)
    }

    @Test
    fun aFailureShowsTheInstallerReasonAndAllowsTryAgain() = runTest {
        var result: ModuleInstallResult = ModuleInstallResult.Failed("  Magisk is not installed  ")
        val vm = BootModuleInstallViewModel(BootModuleInstaller { result })
        vm.install()
        assertEquals(ModuleInstallUiState.Failed("Magisk is not installed"), vm.uiState.value)
        result = ModuleInstallResult.Installed(restartNeeded = false)
        vm.install()
        assertEquals(ModuleInstallUiState.Installed(false), vm.uiState.value)
    }

    @Test
    fun anInstallerCrashIsAFailureWithNoReason() = runTest {
        val vm = BootModuleInstallViewModel(BootModuleInstaller { error("socket closed") })
        vm.install()
        assertEquals(ModuleInstallUiState.Failed(null), vm.uiState.value)
        vm.dismiss()
        assertEquals(ModuleInstallUiState.Ready, vm.uiState.value)
    }
}
