package dev.nightjar.mast.quality.overload

import android.content.Context
import android.os.Debug
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.NormalizedEvent
import javax.inject.Inject

/**
 * An analyzer that uses too much CPU on purpose, for the analyzer overload tests.
 *
 * While [OverloadSwitch] is off, every step returns at once and changes nothing. While it is on,
 * each load event ([OverloadLoad.TYPE_LOAD]) uses the set thread CPU time, which is more than the
 * budget of the descriptor, so the scheduler sees overruns and must throttle the analyzer. Other
 * events, probe events and timer ticks never use CPU. The analyzer has no state and never makes a
 * finding.
 *
 * The descriptor is the asset [DESCRIPTOR_ASSET] of this module. The module is in debug builds
 * only, so a release build has neither the analyzer nor its descriptor.
 *
 * @param switch The switch that the debug control turns on.
 * @param descriptorText Reads the descriptor YAML.
 * @param cpuNs The thread CPU clock in nanoseconds, or a negative value when the device cannot
 *   measure it.
 * @param wallNs A monotonic clock in nanoseconds. It limits a step when the CPU clock does not
 *   move, for example when the thread waits for a CPU.
 */
public class BusyAnalyzer internal constructor(
    private val switch: OverloadSwitch,
    private val descriptorText: () -> String,
    private val cpuNs: () -> Long,
    private val wallNs: () -> Long,
) : Analyzer {

    @Inject
    public constructor(@ApplicationContext context: Context, switch: OverloadSwitch) : this(
        switch = switch,
        descriptorText = { context.assets.open(DESCRIPTOR_ASSET).bufferedReader().use { it.readText() } },
        cpuNs = Debug::threadCpuTimeNanos,
        wallNs = System::nanoTime,
    )

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    // The scheduler reads the descriptor when it loads the analyzers. A read error must reach it
    // as a runtime exception, so that it rejects only this analyzer.
    override val descriptor: AnalyzerDescriptor by lazy {
        try {
            AnalyzerDescriptorYaml.decode(descriptorText())
        } catch (e: Exception) {
            throw IllegalStateException("The busy analyzer descriptor cannot be read: ${e.javaClass.simpleName}", e)
        }
    }

    @Volatile
    private var sink = 0L

    override fun initialState(): ByteArray = EMPTY

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep =
        step(event, state)

    /** The work of [onEvent]. It does not read the SIM context. */
    internal fun step(event: NormalizedEvent, state: ByteArray): AnalyzerStep {
        if (event.generic_event?.type != OverloadLoad.TYPE_LOAD) return AnalyzerStep.unchanged(state)
        val cpuMs = switch.cpuMsNow()
        if (cpuMs <= 0) {
            switch.recordIgnored()
            return AnalyzerStep.unchanged(state)
        }
        switch.recordBusy(burn(cpuMs))
        return AnalyzerStep.unchanged(state)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    /**
     * Uses [cpuMs] of thread CPU time and returns the time used, in nanoseconds. When the device
     * cannot measure thread CPU time, it uses the monotonic clock instead. A step never takes more
     * than [WALL_LIMIT_FACTOR] times [cpuMs] plus [WALL_SLACK_NS] of monotonic time.
     */
    internal fun burn(cpuMs: Int): Long {
        val targetNs = cpuMs.toLong() * NS_PER_MS
        val wallLimitNs = targetNs * WALL_LIMIT_FACTOR + WALL_SLACK_NS
        val startCpu = cpuNs()
        val startWall = wallNs()
        var value = sink
        var used: Long
        while (true) {
            repeat(SPIN_ROUNDS) { value = value * LCG_MULTIPLIER + LCG_INCREMENT }
            val cpu = cpuNs()
            val wall = wallNs() - startWall
            used = if (startCpu >= 0L && cpu >= 0L) cpu - startCpu else wall
            if (used >= targetNs || wall >= wallLimitNs) break
        }
        // The volatile write keeps the loop from being removed as dead code.
        sink = value
        return used.coerceAtLeast(0L)
    }

    public companion object {
        /** The analyzer ID, the same as the descriptor ID. */
        public const val ID: String = "quality_overload"

        /** The analyzer version, the same as the descriptor version. */
        public const val VERSION: Int = 1

        /** The descriptor asset path. */
        public const val DESCRIPTOR_ASSET: String = "analyzers/quality-overload.yaml"

        private val EMPTY = ByteArray(0)
        private const val NS_PER_MS = 1_000_000L
        private const val WALL_LIMIT_FACTOR = 4L
        private const val WALL_SLACK_NS = 50L * NS_PER_MS
        private const val SPIN_ROUNDS = 256
        private const val LCG_MULTIPLIER = 6364136223846793005L
        private const val LCG_INCREMENT = 1442695040888963407L
    }
}
