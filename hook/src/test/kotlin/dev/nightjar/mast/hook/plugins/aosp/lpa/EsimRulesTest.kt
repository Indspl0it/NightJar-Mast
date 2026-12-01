package dev.nightjar.mast.hook.plugins.aosp.lpa

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.PolicySnapshot
import org.junit.After
import org.junit.Test

class EsimRulesTest {
    @After
    fun reset() {
        EsimConfirmGuard.confirm = false
    }

    private fun request(
        callingPackage: String?,
        consent: Boolean = false,
        foreground: Boolean? = null,
        operation: EsimOperation = EsimOperation.DOWNLOAD,
    ) = EsimRequest(operation, callingPackage, consent, foreground, switchAfterDownload = false)

    private fun snapshot(mode: PolicySnapshot.Mode, hookId: String = EsimConfirmPlugin.ID) = PolicySnapshot(
        version = 1,
        hooks = listOf(PolicySnapshot.HookPolicy(hook_id = hookId, mode = mode)),
    )

    @Test
    fun userStartedSignals() {
        assertThat(EsimConfirm.userStarted(request("com.example.carrier", consent = true))).isTrue()
        assertThat(EsimConfirm.userStarted(request(EsimConfirm.SETTINGS_PACKAGE))).isTrue()
        assertThat(EsimConfirm.userStarted(request("com.google.android.euicc", foreground = true))).isTrue()
        assertThat(EsimConfirm.userStarted(request("com.android.euicc", foreground = true))).isTrue()
    }

    @Test
    fun otherRequestsAreNotUserStarted() {
        assertThat(EsimConfirm.userStarted(request("com.example.carrier"))).isFalse()
        assertThat(EsimConfirm.userStarted(request("com.example.carrier", foreground = true))).isFalse()
        assertThat(EsimConfirm.userStarted(request("com.google.android.euicc", foreground = false))).isFalse()
        assertThat(EsimConfirm.userStarted(request("com.google.android.euicc", foreground = null))).isFalse()
        assertThat(EsimConfirm.userStarted(request(null))).isFalse()
    }

    @Test
    fun confirmationNeedsTheSwitchAndNeverCoversADisable() {
        val carrier = request("com.example.carrier")
        assertThat(EsimConfirm.needsConfirmation(carrier, confirmOn = true)).isTrue()
        assertThat(EsimConfirm.needsConfirmation(carrier, confirmOn = false)).isFalse()
        val disable = request("com.example.carrier", operation = EsimOperation.DISABLE)
        assertThat(EsimConfirm.needsConfirmation(disable, confirmOn = true)).isFalse()
    }

    @Test
    fun eventCarriesNoProfileDataAndCleansThePackage() {
        val event = EsimConfirm.event(EsimConfirm.EVENT_TYPE, request("bad pkg;\nname"), "observed", false, 1, 2)
        val fields = event.generic_event!!.fields
        assertThat(fields.keys).containsExactly(
            "operation", "caller_package", "user_started", "switch_after_download", "outcome", "notify_user",
        )
        assertThat(fields["caller_package"]).isEqualTo("badpkgname")
        val unknown = EsimConfirm.event(EsimConfirm.EVENT_TYPE, request(null), "x", false, 1, 2)
        assertThat(unknown.generic_event!!.fields["caller_package"]).isEqualTo("unknown")
    }

    @Test
    fun policyModes() {
        assertThat(EsimConfirmPolicy.confirmOf(snapshot(PolicySnapshot.Mode.MODE_CONFIRM))).isTrue()
        assertThat(EsimConfirmPolicy.confirmOf(snapshot(PolicySnapshot.Mode.MODE_BLOCK))).isTrue()
        assertThat(EsimConfirmPolicy.confirmOf(snapshot(PolicySnapshot.Mode.MODE_OBSERVE))).isFalse()
        assertThat(EsimConfirmPolicy.confirmOf(snapshot(PolicySnapshot.Mode.MODE_UNSPECIFIED))).isFalse()
        assertThat(EsimConfirmPolicy.confirmOf(snapshot(PolicySnapshot.Mode.MODE_CONFIRM, "other_hook"))).isFalse()
        assertThat(EsimConfirmPolicy.confirmOf(PolicySnapshot(version = 1))).isFalse()
    }

    @Test
    fun applySetsTheGuard() {
        EsimConfirmPolicy.apply(snapshot(PolicySnapshot.Mode.MODE_CONFIRM))
        assertThat(EsimConfirmGuard.confirm).isTrue()
        EsimConfirmPolicy.apply(PolicySnapshot(version = 2))
        assertThat(EsimConfirmGuard.confirm).isFalse()
    }
}
