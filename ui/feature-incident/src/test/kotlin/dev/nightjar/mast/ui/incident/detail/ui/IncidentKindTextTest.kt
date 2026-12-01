package dev.nightjar.mast.ui.incident.detail.ui

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The words for each incident type and verdict. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class IncidentKindTextTest {
    @Test
    fun `every incident type has a title for each verdict`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        for (type in IncidentType.entries) {
            for (verdict in Verdict.entries) {
                assertThat(context.getString(kindRes(type, verdict))).isNotEmpty()
            }
        }
    }
}
