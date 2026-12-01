package dev.nightjar.mast.hook.entry

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class HookScopeTest {

    @Test
    fun onlyThePhoneScopeIsRequired() {
        assertThat(HookScope.entries.filter { it.required }).containsExactly(HookScope.PHONE)
        assertThat(HookScope.PHONE.packages).containsExactly("com.android.phone")
    }

    @Test
    fun optionalScopesCoverSystemAndLpa() {
        assertThat(HookScope.SYSTEM.packages).containsExactly("android")
        assertThat(HookScope.LPA.packages).isNotEmpty()
    }

    @Test
    fun noPackageBelongsToTwoScopes() {
        assertThat(HookScope.allPackages).containsNoDuplicates()
    }

    @Test
    fun mainProcessOfEachScopedPackageMapsToItsOwnScope() {
        HookScope.entries.forEach { scope ->
            scope.packages.forEach { pkg ->
                assertThat(HookScope.forProcess(pkg, pkg)).isEqualTo(scope)
            }
        }
    }

    @Test
    fun sideProcessOfAScopedPackageIsNotInScope() {
        assertThat(HookScope.forProcess("com.android.phone", "com.android.phone:remote")).isNull()
    }

    @Test
    fun unrelatedPackageAndMissingNamesAreNotInScope() {
        assertThat(HookScope.forProcess("com.example.app", "com.example.app")).isNull()
        assertThat(HookScope.forProcess(null, "com.android.phone")).isNull()
        assertThat(HookScope.forProcess("com.android.phone", null)).isNull()
    }

    @Test
    fun lpaPackageInThePhoneProcessIsInScope() {
        assertThat(HookScope.forProcess("com.android.euicc", "com.android.phone")).isEqualTo(HookScope.LPA)
    }

    @Test
    fun sideProcessOfAnLpaPackageIsNotInScope() {
        assertThat(HookScope.forProcess("com.android.euicc", "com.android.euicc:x")).isNull()
    }

    @Test
    fun tunnelScopeHoldsOnlyTheMessageTunnelPackage() {
        assertThat(HookScope.QCRIL_TUNNEL.packages).containsExactly("com.qualcomm.qcrilmsgtunnel")
        assertThat(HookScope.QCRIL_TUNNEL.required).isFalse()
    }

    @Test
    fun subsysScopeHoldsOnlyTheOplusSubsystemPackageInItsOwnProcess() {
        assertThat(HookScope.OEM_SERVICE.packages).containsExactly("com.oplus.subsys")
        assertThat(HookScope.OEM_SERVICE.required).isFalse()
        assertThat(HookScope.forProcess("com.oplus.subsys", "com.oplus.subsys")).isEqualTo(HookScope.OEM_SERVICE)
        assertThat(HookScope.forProcess("com.oplus.subsys", "com.oplus.subsys:other")).isNull()
        assertThat(HookScope.forProcess("com.oplus.subsys", HookScope.QTI_PHONE_PROCESS)).isNull()
    }

    @Test
    fun tunnelPackageInTheQtiPhoneProcessIsInTheTunnelScope() {
        assertThat(HookScope.forProcess("com.qualcomm.qcrilmsgtunnel", HookScope.QTI_PHONE_PROCESS))
            .isEqualTo(HookScope.QCRIL_TUNNEL)
        // Other builds run the tunnel in the phone process.
        assertThat(HookScope.forProcess("com.qualcomm.qcrilmsgtunnel", "com.android.phone"))
            .isEqualTo(HookScope.QCRIL_TUNNEL)
    }

    @Test
    fun noOtherPackageIsInScopeInTheQtiPhoneProcess() {
        val others = HookScope.allPackages - HookScope.QCRIL_TUNNEL.packages
        assertThat(others).isNotEmpty()
        others.forEach { pkg ->
            assertThat(HookScope.forProcess(pkg, HookScope.QTI_PHONE_PROCESS)).isNull()
        }
        assertThat(HookScope.forProcess("com.example.app", HookScope.QTI_PHONE_PROCESS)).isNull()
        assertThat(HookScope.forProcess(HookScope.QTI_PHONE_PROCESS, HookScope.QTI_PHONE_PROCESS)).isNull()
    }

    @Test
    fun sideProcessOfTheTunnelPackageIsNotInScope() {
        assertThat(HookScope.forProcess("com.qualcomm.qcrilmsgtunnel", "com.qti.phone:remote")).isNull()
        assertThat(HookScope.forProcess("com.qualcomm.qcrilmsgtunnel", "com.example.app")).isNull()
    }

    @Test
    fun unscopedPackageInThePhoneProcessIsNotInScope() {
        assertThat(HookScope.forProcess("com.example.app", "com.android.phone")).isNull()
    }

    @Test
    fun cellBroadcastPackagesAreNotInAnyScope() {
        assertThat(HookScope.allPackages.filter { "cellbroadcast" in it }).isEmpty()
        assertThat(HookScope.forProcess("com.android.cellbroadcastservice", "com.android.phone")).isNull()
        assertThat(HookScope.forProcess("com.android.cellbroadcastservice", "com.android.networkstack.process")).isNull()
    }
}
