package dev.nightjar.mast.detection.dsl

import dev.nightjar.mast.core.api.analyzer.descriptor.FieldScope
import kotlin.time.Duration

/** Schema, context and helpers shared by the guard tests. Synthetic values only. */
internal object GuardFixtures {
    val IDENTITY_TYPE = GuardType.Enum("IdentityType", setOf("IMSI", "IMEI", "IMEISV", "TMSI", "GUTI"))

    val NET_TYPE = GuardType.Enum("NetType", setOf("GSM", "LTE", "NR_SA", "NR_NSA"))

    val SCHEMA = MapGuardSchema(
        eventFields = mapOf(
            "IdentityRequested" to mapOf(
                listOf("identity_type") to IDENTITY_TYPE,
                listOf("security_state") to GuardType.SECURITY_STATE,
                listOf("cell") to GuardType.Tower,
                listOf("plmn") to GuardType.Text,
            ),
            "SecurityModeObserved" to mapOf(
                listOf("cipher_level") to GuardType.Number,
                listOf("cell") to GuardType.Tower,
            ),
            "RegistrationState" to mapOf(
                listOf("net_type") to NET_TYPE,
                listOf("age") to GuardType.Span,
                listOf("cell") to GuardType.Tower,
                listOf("plmn") to GuardType.Text,
            ),
            // The same field name with another type than in RegistrationState.
            "CellChanged" to mapOf(
                listOf("plmn") to GuardType.Number,
            ),
        ),
        contextFields = mapOf(
            listOf("cell", "pci") to GuardType.Number,
            listOf("cell", "plmn") to GuardType.Text,
            listOf("serving") to GuardType.Tower,
            listOf("attached") to GuardType.Bool,
        ),
        metrics = setOf("identity_requests", "paging_rate"),
    )

    val IDENTITY: Set<String> = setOf("IdentityRequested")

    /**
     * A clock that never moves. Tests of guard logic use it, so the wall-clock time budget
     * cannot stop an evaluation on a slow or cold test JVM. Time-budget tests use their own
     * stepping clocks.
     */
    val FROZEN_CLOCK: () -> Long = { 0L }

    fun guard(text: String, eventTypes: Set<String> = IDENTITY): CompiledGuard =
        when (val result = GuardCompiler.condition(text, SCHEMA, eventTypes)) {
            is GuardCompileResult.Ok -> result.value
            is GuardCompileResult.Failed -> throw AssertionError("\"$text\" did not compile: ${result.error}")
        }

    fun error(text: String, eventTypes: Set<String> = IDENTITY): GuardCompileError =
        when (val result = GuardCompiler.condition(text, SCHEMA, eventTypes)) {
            is GuardCompileResult.Ok -> throw AssertionError("\"$text\" compiled, but it must not")
            is GuardCompileResult.Failed -> result.error
        }
}

/**
 * A [GuardContext] with fixed answers. Null fields mean "not known". Every call is recorded in
 * [calls], so tests can check short-circuit evaluation.
 */
internal class FakeGuardContext(
    var event: Map<List<String>, GuardValue> = emptyMap(),
    var ctx: Map<List<String>, GuardValue> = emptyMap(),
    var seen: Map<String, Boolean> = emptyMap(),
    var counts: Map<String, Long> = emptyMap(),
    var homePlmn: Boolean? = null,
    var homeNetwork: Boolean? = null,
    var roaming: Boolean? = null,
    var recentLongDisconnect: Boolean? = null,
    var twoGNormalHere: Boolean? = null,
    var familiarArea: Boolean? = null,
    var attachWindow: Boolean? = null,
    var securityState: GuardValue = GuardValue.Unknown,
    var selfInduced: Boolean? = null,
    var tail: Double? = null,
    var ratio: Double? = null,
    var failure: Exception? = null,
) : GuardContext {
    val calls = mutableListOf<String>()

    private fun <T> answer(call: String, value: T): T {
        calls += call
        failure?.let { throw it }
        return value
    }

    override fun eventField(path: List<String>): GuardValue =
        answer("event.${path.joinToString(".")}", event[path] ?: GuardValue.Unknown)

    override fun contextField(path: List<String>): GuardValue =
        answer("ctx.${path.joinToString(".")}", ctx[path] ?: GuardValue.Unknown)

    override fun seen(eventType: String, window: Duration?): Boolean? =
        answer("seen($eventType, $window)", seen[eventType])

    override fun count(eventType: String, window: Duration): Long? =
        answer("count($eventType, $window)", counts[eventType])

    override fun homePlmn(scope: FieldScope, path: List<String>): Boolean? =
        answer("homePlmn(${scope.keyword}.${path.joinToString(".")})", homePlmn)

    override fun homeNetwork(): Boolean? = answer("homeNetwork()", homeNetwork)

    override fun roaming(): Boolean? = answer("roaming()", roaming)

    override fun recentLongDisconnect(minutes: Long): Boolean? =
        answer("recentLongDisconnect($minutes)", recentLongDisconnect)

    override fun twoGNormalHere(): Boolean? = answer("twoGNormalHere()", twoGNormalHere)

    override fun familiarArea(): Boolean? = answer("familiarArea()", familiarArea)

    override fun attachWindow(): Boolean? = answer("attachWindow()", attachWindow)

    override fun securityState(): GuardValue = answer("securityState()", securityState)

    override fun selfInducedNetTypeChange(seconds: Long): Boolean? =
        answer("selfInducedNetTypeChange($seconds)", selfInduced)

    override fun baselineTail(metric: String, value: Double): Double? = answer("tail($metric, $value)", tail)

    override fun baselineRatio(metric: String, value: Double): Double? = answer("ratio($metric, $value)", ratio)
}
