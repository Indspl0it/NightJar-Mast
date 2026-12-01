package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.research.qmi.QmiRefusal
import dev.nightjar.mast.research.qmi.QmiRefusedException
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class QmiRefusalMappingTest {
    @Test
    fun `bridge refusal codes map to the console reasons`() {
        assertThat(qmiRefusalOf("message_not_allowed")).isEqualTo(QmiRefusal.NOT_ALLOWED)
        assertThat(qmiRefusalOf("service_not_allowed")).isEqualTo(QmiRefusal.NOT_ALLOWED)
        assertThat(qmiRefusalOf("research_mode_off")).isEqualTo(QmiRefusal.LOCKED)
        assertThat(qmiRefusalOf("qmi_busy")).isEqualTo(QmiRefusal.BUSY)
        assertThat(qmiRefusalOf("read_busy")).isEqualTo(QmiRefusal.BUSY)
        assertThat(qmiRefusalOf("something_new")).isNull()
    }

    @Test
    fun `a refused read throws the reason and an unknown refusal stays a plain failure`() {
        val known = assertThrows(QmiRefusedException::class.java) {
            payloadOf(CommandOutcome.Refused(RefuseReason.NOT_ALLOW_LISTED, "message_not_allowed"))
        }
        assertThat(known.reason).isEqualTo(QmiRefusal.NOT_ALLOWED)
        val unknown = assertThrows(IOException::class.java) {
            payloadOf(CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "something_new"))
        }
        assertThat(unknown).isNotInstanceOf(QmiRefusedException::class.java)
    }
}
