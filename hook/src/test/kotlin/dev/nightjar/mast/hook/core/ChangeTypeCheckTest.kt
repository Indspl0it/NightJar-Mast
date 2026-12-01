package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Member
import org.junit.Test

/**
 * Staged values must fit the hooked member's declared types. On any mismatch every staged change
 * is dropped, the original call runs unmodified, and the failure is counted.
 */
class ChangeTypeCheckTest {

    private val h = Harness()

    private val dialWithSlot: Member =
        FakeTelephony::class.java.getDeclaredMethod("dial", String::class.java, Int::class.javaPrimitiveType)
    private val reset: Member = FakeTelephony::class.java.getDeclaredMethod("reset")
    private val constructor: Member = FakeTelephony::class.java.getDeclaredConstructor()

    private fun hook(target: Member, cb: HookCallback) {
        h.start(TestPlugin("typed", onInstall = { _, sink -> sink.safeHook(target, cb) }))
    }

    private fun callDialWithSlot(number: String, slot: Int): Any? =
        h.backend.invoke(dialWithSlot, h.telephony, arrayOf(number, slot)) { args ->
            h.telephony.dial(args[0] as String, args[1] as Int)
        }

    private fun singleFailure(): HookReport.Failed = h.reporter.of<HookReport.Failed>().single()

    @Test
    fun wrongResultTypeIsRejectedAndTheOriginalRuns() {
        hook(DIAL, callback(onBefore = { it.replaceResult("not an int") }))

        assertThat(h.dial("123")).isEqualTo(3)
        assertThat(h.telephony.dialled).containsExactly("123")
        assertThat(singleFailure()).isEqualTo(HookReport.Failed("typed", "before change: result type", "RejectedHookChange", 1))
    }

    @Test
    fun nullResultForAPrimitiveReturnIsRejected() {
        hook(DIAL, callback(onAfter = { it.replaceResult(null) }))

        assertThat(h.dial("123")).isEqualTo(3)
        assertThat(singleFailure().where).isEqualTo("after change: result type")
    }

    @Test
    fun otherBoxedTypeForAPrimitiveReturnIsRejected() {
        hook(DIAL, callback(onBefore = { it.replaceResult(3L) }))

        assertThat(h.dial("123")).isEqualTo(3)
        assertThat(singleFailure().error).isEqualTo("RejectedHookChange")
    }

    @Test
    fun matchingBoxedResultIsAccepted() {
        hook(DIAL, callback(onBefore = { it.replaceResult(9) }))

        assertThat(h.dial("123")).isEqualTo(9)
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun wrongArgumentTypeDropsEveryStagedChange() {
        hook(
            dialWithSlot,
            callback(onBefore = { call ->
                call.replaceArg(0, "999")
                call.replaceArg(1, "not an int")
                call.replaceResult(0)
            }),
        )

        assertThat(callDialWithSlot("12", 1)).isEqualTo(3)
        assertThat(singleFailure().where).isEqualTo("before change: argument 1 type")
    }

    @Test
    fun nullForAPrimitiveArgumentIsRejected() {
        hook(dialWithSlot, callback(onBefore = { it.replaceArg(1, null) }))

        assertThat(callDialWithSlot("12", 1)).isEqualTo(3)
        assertThat(singleFailure().where).isEqualTo("before change: argument 1 type")
    }

    @Test
    fun boxedPrimitiveArgumentIsAccepted() {
        hook(dialWithSlot, callback(onBefore = { it.replaceArg(1, 5) }))

        assertThat(callDialWithSlot("12", 1)).isEqualTo(7)
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun nullForAReferenceArgumentIsAccepted() {
        var seenNumber: Any? = "unset"
        hook(DIAL, callback(onBefore = { it.replaceArg(0, null) }))

        val result = h.backend.invoke(DIAL, h.telephony, arrayOf("12")) { args ->
            seenNumber = args[0]
            99
        }

        assertThat(result).isEqualTo(99)
        assertThat(seenNumber).isNull()
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun voidMethodTakesOnlyANullResult() {
        hook(reset, callback(onBefore = { it.replaceResult(Unit) }))

        h.backend.invoke(reset, h.telephony, arrayOf()) { h.telephony.reset() }

        assertThat(h.telephony.resets).isEqualTo(1)
        assertThat(singleFailure().where).isEqualTo("before change: result type")
    }

    @Test
    fun nullResultOnAVoidMethodIsAccepted() {
        hook(reset, callback(onBefore = { it.replaceResult(null) }))

        h.backend.invoke(reset, h.telephony, arrayOf()) { h.telephony.reset() }

        assertThat(h.telephony.resets).isEqualTo(0)
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun constructorTakesOnlyANullResult() {
        var originalRan = false
        hook(constructor, callback(onBefore = { it.replaceResult(FakeTelephony()) }))

        h.backend.invoke(constructor, null, arrayOf()) { originalRan = true; null }

        assertThat(originalRan).isTrue()
        assertThat(singleFailure().where).isEqualTo("before change: result type")
    }

    @Test
    fun subclassInstanceFitsAReferenceType() {
        val target = FakeTelephony::class.java.getDeclaredMethod("fill", ByteArray::class.java, Array<String>::class.java)
        hook(target, callback(onBefore = { it.replaceArg(1, arrayOf("a", "b", "c")) }))

        val result = h.backend.invoke(target, h.telephony, arrayOf(ByteArray(2), arrayOf("x"))) { args ->
            @Suppress("UNCHECKED_CAST")
            h.telephony.fill(args[0] as ByteArray, args[1] as Array<String>)
        }

        assertThat(result).isEqualTo(5)
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun repeatedMismatchesReachTheSelfDisableLimit() {
        hook(DIAL, callback(onBefore = { it.replaceResult("bad") }))

        h.dial("1")

        assertThat(h.runtime.stateOf("typed")!!.disabled).isTrue()
        assertThat(h.reporter.of<HookReport.Disabled>()).hasSize(1)
    }
}
