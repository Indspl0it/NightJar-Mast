package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

/** A throwing callback never reaches telephony code, and the original call runs unmodified. */
class IsolationWrapperTest {

    private val h = Harness()

    @Test
    fun beforeThatThrowsLeavesTheOriginalCallUnmodified() {
        h.hookDial(
            "throws_before",
            callback(onBefore = { call ->
                call.replaceArg(0, "changed")
                call.replaceResult(-1)
                throw IllegalStateException("callback bug")
            }),
        )

        val result = h.dial("112")

        assertThat(result).isEqualTo(3)
        assertThat(h.telephony.dialled).containsExactly("112")
        assertThat(h.runtime.stateOf("throws_before")!!.totalFailures).isEqualTo(1)
        assertThat(h.reporter.of<HookReport.Failed>().single())
            .isEqualTo(HookReport.Failed("throws_before", "before", "IllegalStateException", 1))
    }

    @Test
    fun errorIsCaughtToo() {
        h.hookDial("throws_error", callback(onBefore = { throw StackOverflowError() }))

        assertThat(h.dial("100")).isEqualTo(3)
        assertThat(h.reporter.of<HookReport.Failed>().single().error).isEqualTo("StackOverflowError")
    }

    @Test
    fun afterThatThrowsKeepsTheOriginalResult() {
        h.hookDial(
            "throws_after",
            callback(onAfter = { call ->
                call.replaceResult(999)
                throw OutOfMemoryError("fake")
            }),
        )

        assertThat(h.dial("12345")).isEqualTo(5)
        assertThat(h.reporter.of<HookReport.Failed>().single().where).isEqualTo("after")
    }

    @Test
    fun originalExceptionPassesThroughUnchanged() {
        val target = FAIL
        h.start(TestPlugin("observes_fail", onInstall = { _, sink -> sink.safeHook(target, callback()) }))

        val thrown = assertThrows(IllegalStateException::class.java) {
            h.backend.invoke(target, h.telephony, arrayOf()) { h.telephony.fail() }
        }

        assertThat(thrown.message).isEqualTo("original failure")
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun changesApplyWhenTheCallbackSucceeds() {
        h.hookDial("changes_arg", callback(onBefore = { it.replaceArg(0, "999999") }))

        assertThat(h.dial("1")).isEqualTo(6)
        assertThat(h.telephony.dialled).containsExactly("999999")
    }

    @Test
    fun replacedResultInBeforeSkipsTheOriginal() {
        h.hookDial("short_circuit", callback(onBefore = { it.replaceResult(42) }))

        assertThat(h.dial("1")).isEqualTo(42)
        assertThat(h.telephony.dialled).isEmpty()
    }

    @Test
    fun switchedOffHookIsPurePassThrough() {
        var runs = 0
        h.hookDial("switchable", callback(onBefore = { runs++; it.replaceResult(0) }))

        h.runtime.switches.setOffIds(listOf("switchable"))
        assertThat(h.dial("123")).isEqualTo(3)
        assertThat(runs).isEqualTo(0)

        h.runtime.switches.setOffIds(emptyList())
        h.dial("123")
        assertThat(runs).isEqualTo(1)
    }

    @Test
    fun globalSwitchTurnsEveryHookIntoPassThrough() {
        var runs = 0
        h.hookDial("any_hook", callback(onBefore = { runs++ }))

        h.runtime.switches.setAllOff(true)
        h.dial("1")

        assertThat(runs).isEqualTo(0)
    }

    @Test
    fun switchListIgnoresBlankEntriesAndTrimsIds() {
        val switches = HookSwitches()
        switches.setOffIds(listOf(" oplus_keylog ", "", "  "))

        assertThat(switches.isOff("oplus_keylog")).isTrue()
        assertThat(switches.isOff("")).isFalse()
    }

    @Test
    fun brokenReporterDoesNotBreakTheCall() {
        val backend = FakeBackend()
        val runtime = HookRuntime(backend, { throw IllegalStateException("reporter down") }, TEST_DEVICE, TEST_API)
        val telephony = FakeTelephony()
        runtime.start(
            PHONE,
            javaClass.classLoader!!,
            listOf(entry(TestPlugin("bad_reporter", onInstall = { _, sink ->
                sink.safeHook(DIAL, callback(onBefore = { throw IllegalArgumentException() }))
            }))),
        )

        val result = backend.invoke(DIAL, telephony, arrayOf("12")) { telephony.dial(it[0] as String) }

        assertThat(result).isEqualTo(2)
        assertThat(runtime.stateOf("bad_reporter")!!.totalFailures).isEqualTo(1)
    }

    @Test
    fun interruptedCallbackKeepsTheInterruptFlag() {
        h.hookDial("interrupts", callback(onBefore = { throw InterruptedException() }))

        try {
            h.dial("1")
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun callbackThatCallsItsOwnHookedMethodDoesNotRecurse() {
        var depth = 0
        h.hookDial(
            "reenters",
            callback(onBefore = {
                depth++
                h.dial("inner")
            }),
        )

        assertThat(h.dial("outer")).isEqualTo(5)
        assertThat(depth).isEqualTo(1)
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun reportsNeverCarryTheExceptionMessage() {
        h.hookDial("leaky", callback(onBefore = { throw IllegalStateException("IMSI 001010000000001") }))

        h.dial("1")

        assertThat(h.reporter.reports.joinToString()).doesNotContain("001010000000001")
    }

    @Test
    fun argumentsCannotChangeAfterTheCall() {
        h.hookDial("late_change", callback(onAfter = { it.replaceArg(0, "x") }))

        assertThat(h.dial("12")).isEqualTo(2)
        assertThat(h.reporter.of<HookReport.Failed>().single().error).isEqualTo("IllegalStateException")
    }

    @Test
    fun outOfRangeArgumentIsAFailureNotACrash() {
        h.hookDial("bad_index", callback(onBefore = { it.replaceArg(5, "x") }))

        assertThat(h.dial("12")).isEqualTo(2)
        assertThat(h.reporter.of<HookReport.Failed>().single().error).isEqualTo("IndexOutOfBoundsException")
    }

    @Test
    fun callbackSeesStagedValues() {
        var seenArg: Any? = null
        var seenResult: Any? = null
        h.hookDial(
            "reads_staged",
            callback(
                onBefore = { call ->
                    call.replaceArg(0, "abc")
                    seenArg = call.arg(0)
                },
                onAfter = { call ->
                    call.replaceResult(7)
                    seenResult = call.result
                },
            ),
        )

        assertThat(h.dial("1")).isEqualTo(7)
        assertThat(seenArg).isEqualTo("abc")
        assertThat(seenResult).isEqualTo(7)
    }

    /** Hook "skip" stages a skip. Hook "flip", which runs next, changes the state before the after phase. */
    private fun skipThenFlip(flip: () -> Unit): MutableList<Boolean> {
        val seen = mutableListOf<Boolean>()
        h.start(
            TestPlugin("skip", onInstall = { _, sink ->
                sink.safeHook(DIAL, callback(onBefore = { it.replaceResult(-1) }, onAfter = { seen += it.beforeCommitted }))
            }),
            TestPlugin("flip", onInstall = { _, sink -> sink.safeHook(DIAL, callback(onBefore = { flip() })) }),
        )
        return seen
    }

    @Test
    fun aCommittedSkipGetsItsAfterPhaseEvenWhenTheHookIsSwitchedOffInBetween() {
        val seen = skipThenFlip { h.runtime.switches.setOffIds(listOf("skip")) }

        assertThat(h.dial("123")).isEqualTo(-1)
        assertThat(seen).containsExactly(true)
        // Switched off now: the next call is pure pass-through and the callback does not run.
        assertThat(h.dial("45")).isEqualTo(2)
        assertThat(seen).containsExactly(true)
    }

    @Test
    fun aHeldOperationGetsItsAfterPhaseWhenTheHookIsSwitchedOffAndTheOriginalRuns() {
        val seen = mutableListOf<Boolean>()
        h.start(
            TestPlugin("hold", onInstall = { _, sink ->
                sink.safeHook(
                    DIAL,
                    callback(
                        onBefore = {
                            it.holdOperation()
                            it.replaceResult(-1)
                            // The hook is switched off while the request is sent.
                            h.runtime.switches.setOffIds(listOf("hold"))
                        },
                        onAfter = { seen += it.beforeCommitted },
                    ),
                )
            }),
        )

        // The wrapper drops the skip, so the original runs. The callback still learns it, once.
        assertThat(h.dial("123")).isEqualTo(3)
        assertThat(h.telephony.dialled).containsExactly("123")
        assertThat(seen).containsExactly(false)
        // Switched off now: the next call is pure pass-through and the callback does not run.
        assertThat(h.dial("45")).isEqualTo(2)
        assertThat(seen).containsExactly(false)
    }
}
