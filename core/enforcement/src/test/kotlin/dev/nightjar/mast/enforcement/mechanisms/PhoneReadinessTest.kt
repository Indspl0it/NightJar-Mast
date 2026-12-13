package dev.nightjar.mast.enforcement.mechanisms

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import org.junit.Test

class PhoneReadinessTest {
    @Test
    fun `a restarting phone process and settings not loaded are not ready, other failures are not`() {
        assertThat(PhoneReadiness.isNotReady(MaskReading.Unavailable(RootBinderReasons.SERVICE_NOT_READY))).isTrue()
        assertThat(PhoneReadiness.isNotReady(MaskReading.Unavailable(PhoneReadiness.NOT_LOADED))).isTrue()
        assertThat(PhoneReadiness.isNotReady(MaskReading.Unavailable("test read failure"))).isFalse()
        assertThat(PhoneReadiness.isNotReady(MaskReading.Mask(1L))).isFalse()
        assertThat(PhoneReadiness.isNotReady(null as MaskReading?)).isFalse()
        assertThat(
            PhoneReadiness.isNotReady(RootBinderResult.Unavailable(RootBinderReasons.SERVICE_NOT_READY, mayHaveRun = true)),
        ).isTrue()
        assertThat(PhoneReadiness.isNotReady(RootBinderResult.Unavailable(RootBinderReasons.API_THROWS, mayHaveRun = false))).isFalse()
        assertThat(PhoneReadiness.refusal().reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(PhoneReadiness.refusal().detail).isEqualTo(PhoneReadiness.DETAIL)
    }
}
