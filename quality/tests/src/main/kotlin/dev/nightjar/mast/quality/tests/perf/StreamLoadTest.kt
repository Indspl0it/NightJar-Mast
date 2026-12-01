package dev.nightjar.mast.quality.tests.perf

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The checks of the stream load run. These tests need no replay and change nothing on the device. */
@RunWith(AndroidJUnit4::class)
class StreamLoadTest {

    @Test
    fun aSteadyRunPasses() {
        val samples = (0..120).map { sample(it * STEP, heap = 50_000L + (it % 3) * 900L) }
        val verdict = judge(samples)
        assertTrue(verdict.problems.toString(), verdict.problems.isEmpty())
    }

    @Test
    fun heapGrowthOverTheLimitFailsAndASpikeDoesNot() {
        val growing = (0..120).map { sample(it * STEP, heap = 50_000L + it * 120L) }
        assertTrue(judge(growing).problems.any { it.startsWith("The Java heap grew") })

        // One reading just before a garbage collection does not move the median.
        val spike = (0..120).map { sample(it * STEP, heap = if (it == 119) 90_000L else 50_000L) }
        assertTrue(judge(spike).problems.toString(), judge(spike).problems.isEmpty())
    }

    @Test
    fun anUnknownHeapNeverPasses() {
        val samples = (0..120).map { sample(it * STEP, heap = if (it > 100) null else 50_000L) }
        val verdict = judge(samples)
        assertNull(verdict.heapGrowthKb)
        assertTrue(verdict.problems.any { it.contains("heap is unknown") })
    }

    @Test
    fun busDropsThrottleDropsAndDisabledAnalyzersFail() {
        val base = (0..120).map { sample(it * STEP) }
        val busDrop = base.mapIndexed { i, s -> if (i > 60) s.copy(busDropped = 3) else s }
        assertTrue(judge(busDrop).problems.any { it.startsWith("The bus dropped 3") })

        val restart = base.mapIndexed { i, s -> s.copy(busDropped = if (i < 60) 5 else 0) }
        assertTrue(judge(restart).problems.any { it.contains("restarted") })

        val queueDrop = base.mapIndexed { i, s -> if (i == 120) s.copy(throttleDrops = 1) else s }
        assertTrue(judge(queueDrop).problems.any { it.startsWith("Throttled queues dropped 1") })

        val disabled = base.mapIndexed { i, s -> if (i == 30) s.copy(disabled = setOf("a")) else s }
        assertTrue(judge(disabled).problems.any { it.contains("disabled") })
    }

    @Test
    fun throttlingIsMeasuredPerAnalyzerAgainstOnePercent() {
        // 121 readings: 1 throttled reading is under 1 %, 2 are over it.
        val one = (0..120).map { sample(it * STEP, throttled = if (it == 7) setOf("a") else emptySet()) }
        assertTrue(judge(one).problems.toString(), judge(one).problems.isEmpty())

        val two = (0..120).map { sample(it * STEP, throttled = if (it in 7..8) setOf("a") else emptySet()) }
        val verdict = judge(two)
        assertEquals("a", verdict.worstThrottledAnalyzer)
        assertTrue(verdict.problems.any { it.startsWith("Analyzer a was throttled") })
    }

    @Test
    fun tooFewOrUnorderedReadingsFail() {
        assertTrue(judge(emptyList()).problems.isNotEmpty())
        assertTrue(judge(listOf(sample(0))).problems.isNotEmpty())
        val unordered = listOf(sample(0), sample(2 * STEP), sample(STEP))
        assertTrue(judge(unordered).problems.any { it.contains("time order") })
    }

    @Test
    fun theJavaHeapLineIsParsed() {
        val meminfo = """
            App Summary
                                   Pss(KB)                        Rss(KB)
                                    ------                         ------
                       Java Heap:    12345                          45678
                     Native Heap:     2222                           3333
        """.trimIndent()
        assertEquals(12_345L, StreamLoad.javaHeapKb(meminfo))
        assertNull(StreamLoad.javaHeapKb("No process found for: dev.nightjar.mast"))
        assertNull(StreamLoad.javaHeapKb("   Java Heap:   n/a"))
        assertNull(StreamLoad.javaHeapKb(""))
    }

    @Test
    fun theSchedulerAnswerIsRead() {
        val answer = JSONObject()
            .put("bus", JSONObject().put("dropped", 4L))
            .put(
                "detection",
                JSONObject().put("state", "running").put(
                    "lanes",
                    JSONArray()
                        .put(lane(run("a", "INLINE", 0), run("b", "THROTTLED", 2)))
                        .put(lane(run("c", "DEGRADED", 1), run("d", "DISABLED", 0))),
                ),
            )
        val reading = StreamLoad.scheduler(answer)
        assertEquals(setOf("b", "c"), reading.throttled)
        assertEquals(setOf("d"), reading.disabled)
        assertEquals(3L, reading.throttleDrops)
        assertEquals(4L, StreamLoad.busDropped(answer))

        val stopped = JSONObject().put("detection", JSONObject().put("state", "starting"))
        assertTrue(runCatching { StreamLoad.scheduler(stopped) }.isFailure)
        val noLanes = JSONObject().put("detection", JSONObject().put("state", "running"))
        assertTrue(runCatching { StreamLoad.scheduler(noLanes) }.isFailure)
    }

    @Test
    fun theDurationArgumentIsChecked() {
        assertEquals(600L, AppStreamLoadTest.parseDurationS(null))
        assertEquals(60L, AppStreamLoadTest.parseDurationS("60"))
        assertEquals(7_200L, AppStreamLoadTest.parseDurationS("7200"))
        listOf("59", "7201", "-1", "x", "99999").forEach { text ->
            assertTrue("$text must be refused", runCatching { AppStreamLoadTest.parseDurationS(text) }.isFailure)
        }
    }

    private fun judge(samples: List<LoadSample>): LoadVerdict =
        StreamLoad.judge(samples, windowMs = 60_000L, maxHeapGrowthKb = 10L * 1_024L, maxThrottledShare = 0.01)

    private fun sample(atMs: Long, heap: Long? = 50_000L, throttled: Set<String> = emptySet()) =
        LoadSample(atMs, heap, busDropped = 0, throttled = throttled, disabled = emptySet(), throttleDrops = 0)

    private fun lane(vararg runs: JSONObject): JSONObject =
        JSONObject().put("analyzers", JSONArray().apply { runs.forEach { put(it) } })

    private fun run(id: String, mode: String, drops: Long): JSONObject =
        JSONObject().put("id", id).put("mode", mode).put("throttledDropped", drops)

    private companion object {
        const val STEP = 5_000L
    }
}
