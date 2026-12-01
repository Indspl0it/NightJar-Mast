package dev.nightjar.mast.hook.plugins.aosp.iradio.indication

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.Harness
import dev.nightjar.mast.hook.core.HookReport
import dev.nightjar.mast.hook.core.PHONE
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PolicySnapshot
import org.junit.Test
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Stands in for the HAL CellularIdentifierDisclosure parcelable: public fields only. */
class FakeDisclosure(
    @JvmField val plmn: String,
    @JvmField val identifier: Int,
    @JvmField val protocolMessage: Int,
    @JvmField val isEmergency: Boolean,
)

/** Stands in for the HAL SecurityAlgorithmUpdate parcelable. */
class FakeAlgorithmUpdate(
    @JvmField val connectionEvent: Int,
    @JvmField val encryption: Int,
    @JvmField val integrity: Int,
    @JvmField val isUnprotectedEmergency: Boolean,
)

/** Stands in for RIL: only the slot field. */
class FakeRil(val mPhoneId: Int?)

/** Stands in for NetworkIndication. */
class FakeNetworkIndication(private val mRil: FakeRil?) {
    val handled = CopyOnWriteArrayList<Any>()

    fun cellularIdentifierDisclosed(indicationType: Int, disclosure: FakeDisclosure) {
        handled += disclosure
    }

    fun securityAlgorithmsUpdated(indicationType: Int, update: FakeAlgorithmUpdate) {
        handled += update
    }

    /** Same name, other form: not a target. */
    fun securityAlgorithmsUpdated(update: FakeAlgorithmUpdate) {
        handled += update
    }

    fun ril(): FakeRil? = mRil
}

/** A class without the indication methods, as on radio HAL before version 3. */
class FakeOldNetworkIndication

class IRadioIndicationPluginTest {
    private val h = Harness()
    private val events = LinkedBlockingQueue<NormalizedEvent>()
    private val attached = CopyOnWriteArrayList<String>()

    private var applier: ((PolicySnapshot) -> Unit)? = null

    private fun plugin(targetClass: String = FakeNetworkIndication::class.java.name) = IRadioIndicationPlugin(
        targetClass = targetClass,
        attach = { attached += it },
        send = { events += it },
        elapsedNanos = { 11L },
        wallMillis = { 22L },
        registerPolicy = { applier = it },
    )

    private val disclosed: Method = FakeNetworkIndication::class.java
        .getDeclaredMethod("cellularIdentifierDisclosed", Int::class.javaPrimitiveType, FakeDisclosure::class.java)
    private val updated: Method = FakeNetworkIndication::class.java
        .getDeclaredMethod("securityAlgorithmsUpdated", Int::class.javaPrimitiveType, FakeAlgorithmUpdate::class.java)

    private fun next(): NormalizedEvent? = events.poll(2, TimeUnit.SECONDS)

    @Test
    fun hooksBothIndicationsOnly() {
        h.start(plugin())
        assertThat(h.backend.installed.map { it.first }).containsExactly(disclosed, updated)
        assertThat(attached).containsExactly(IRadioIndicationPlugin.ID)
    }

    @Test
    fun disclosureBecomesAnIdentityEventWithTheSlot() {
        h.start(plugin())
        val indication = FakeNetworkIndication(FakeRil(1))
        val disclosure = FakeDisclosure(plmn = "00101", identifier = 1, protocolMessage = 1, isEmergency = false)
        h.backend.invoke(disclosed, indication, arrayOf(0, disclosure)) { args ->
            indication.cellularIdentifierDisclosed(args[0] as Int, args[1] as FakeDisclosure)
        }
        val event = next()!!
        assertThat(event.sim).isEqualTo(1)
        assertThat(event.ts_elapsed_ns).isEqualTo(11L)
        assertThat(event.identity_requested!!.identity_type).isEqualTo(IdentityType.IDENTITY_TYPE_IMSI)
        // The stock handler still ran with the same object.
        assertThat(indication.handled).containsExactly(disclosure)
    }

    @Test
    fun algorithmUpdateBecomesASecurityModeEvent() {
        h.start(plugin())
        val indication = FakeNetworkIndication(FakeRil(0))
        val update = FakeAlgorithmUpdate(4, encryption = 43, integrity = 43, isUnprotectedEmergency = false)
        h.backend.invoke(updated, indication, arrayOf(0, update)) { args ->
            indication.securityAlgorithmsUpdated(args[0] as Int, args[1] as FakeAlgorithmUpdate)
        }
        assertThat(next()!!.security_mode_observed!!.enc_alg).isEqualTo(CipherAlg.CIPHER_ALG_EEA2)
        assertThat(indication.handled).containsExactly(update)
    }

    @Test
    fun imsUpdateSendsNothing() {
        h.start(plugin())
        val indication = FakeNetworkIndication(FakeRil(0))
        val update = FakeAlgorithmUpdate(6, encryption = 69, integrity = 74, isUnprotectedEmergency = false)
        h.backend.invoke(updated, indication, arrayOf(0, update)) { args ->
            indication.securityAlgorithmsUpdated(args[0] as Int, args[1] as FakeAlgorithmUpdate)
        }
        assertThat(events.poll(300, TimeUnit.MILLISECONDS)).isNull()
        assertThat(indication.handled).containsExactly(update)
    }

    @Test
    fun unknownSlotIsSentAsUnknown() {
        h.start(plugin())
        val indication = FakeNetworkIndication(null)
        val disclosure = FakeDisclosure("00101", 2, 7, false)
        h.backend.invoke(disclosed, indication, arrayOf(0, disclosure)) { args ->
            indication.cellularIdentifierDisclosed(args[0] as Int, args[1] as FakeDisclosure)
        }
        assertThat(next()!!.sim).isEqualTo(IndicationEvents.UNKNOWN_SIM)
    }

    @Test
    fun unreadablePayloadSendsNothing() {
        assertThat(IndicationReader.disclosure(Any())).isNull()
        assertThat(IndicationReader.algorithms(null)).isNull()
        assertThat(IndicationReader.slotOf(Any())).isEqualTo(IndicationEvents.UNKNOWN_SIM)
        assertThat(IndicationReader.slotOf(FakeNetworkIndication(FakeRil(-2)))).isEqualTo(IndicationEvents.UNKNOWN_SIM)
    }

    @Test
    fun oldRadioHalReportsBothMethodsUnresolved() {
        h.start(plugin(FakeOldNetworkIndication::class.java.name))
        assertThat(h.backend.installed).isEmpty()
        assertThat(h.reporter.of<HookReport.Unresolved>().map { it.target })
            .containsAtLeast(
                "${FakeOldNetworkIndication::class.java.name}#cellularIdentifierDisclosed",
                "${FakeOldNetworkIndication::class.java.name}#securityAlgorithmsUpdated",
            )
        assertThat(attached).isEmpty()
    }

    @Test
    fun missingClassIsUnresolved() {
        h.start(plugin("com.example.NoSuchIndication"))
        assertThat(h.reporter.of<HookReport.Unresolved>().map { it.target }).contains("com.example.NoSuchIndication")
    }

    @Test
    fun aPhoneWithoutASenderStillHooksBothIndications() {
        h.start(plugin(), packageName = PHONE)

        assertThat(h.backend.installed.map { it.first }).containsExactly(disclosed, updated)
        assertThat(h.reporter.of<HookReport.Unresolved>()).isEmpty()
    }

    @Test
    fun theProfileNotesTheIndicationsThatThisBuildDoesNotSend() {
        h.start(plugin(), packageName = PHONE)

        send("cellularIdentifierDisclosed|securityAlgorithmsUpdated")
        awaitNote("securityAlgorithmsUpdated")

        val notes = h.reporter.of<HookReport.Hooked>().filter { it.note.isNotEmpty() }
        assertThat(notes.map { it.target }).containsExactly(
            "${FakeNetworkIndication::class.java.name}#cellularIdentifierDisclosed",
            "${FakeNetworkIndication::class.java.name}#securityAlgorithmsUpdated",
        )
        assertThat(notes.map { it.note }.distinct()).containsExactly(IRadioIndicationPlugin.NOT_SENT_NOTE)
        // Still hooked: a build that starts to send the indication is seen.
        assertThat(h.backend.installed).hasSize(2)
    }

    @Test
    fun aProfileWithNoNotSentNamesAddsNoNote() {
        h.start(plugin(), packageName = PHONE)

        send("")
        send("securityAlgorithmsUpdated")
        awaitNote("securityAlgorithmsUpdated")

        // The empty snapshot never noted the other indication.
        val notes = h.reporter.of<HookReport.Hooked>().filter { it.note.isNotEmpty() }.map { it.target.substringAfter('#') }
        assertThat(notes).doesNotContain("cellularIdentifierDisclosed")
    }

    private fun awaitNote(method: String) {
        val seen = h.reporter.awaitReport { it is HookReport.Hooked && it.note.isNotEmpty() && it.target.endsWith("#$method") }
        assertThat(seen).isTrue()
    }

    private fun send(names: String) {
        applier!!(
            PolicySnapshot(
                version = 1,
                hooks = listOf(
                    PolicySnapshot.HookPolicy(
                        hook_id = IRadioIndicationPlugin.ID,
                        mode = PolicySnapshot.Mode.MODE_OBSERVE,
                        params = listOf(PolicySnapshot.Param(IRadioIndicationPlugin.NOT_SENT_ITEM, names)),
                    ),
                ),
            ),
        )
    }
}
