package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.GateId
import org.junit.Test
import java.io.File

/** Rules for the gate lists of the shipped analyzer descriptors. */
class ShippedDescriptorGatesTest {

    private val descriptors by lazy {
        File("src/main/assets/analyzers").listFiles().orEmpty()
            .filter { it.name.endsWith(".yaml") }
            .map { AnalyzerDescriptorYaml.decode(it.readText()) }
    }

    @Test
    fun `no descriptor lowers a verdict with the not recent long disconnection gate`() {
        // That gate fires when there was NO long signal loss, which is the normal case. As a verdict
        // gate it would lower every real signal and leave the harmless case (a return from a
        // flight) high. The return from a long loss is part of the attach window gate.
        val users = descriptors.filter { d ->
            GateId.NOT_RECENT_LONG_DISCONNECT in d.gates ||
                d.signals.any { GateId.NOT_RECENT_LONG_DISCONNECT in it.gates.orEmpty() }
        }.map { it.id }
        assertWithMessage("descriptors that list the gate").that(users).isEmpty()
    }

    @Test
    fun `jamming and good radio deregistration keep the attach window gate for a return from a long loss`() {
        for (id in listOf("jamming", "good_radio_deregistration")) {
            val descriptor = descriptors.single { it.id == id }
            assertWithMessage(id).that(descriptor.gates).contains(GateId.ATTACH_WINDOW)
        }
    }
}
