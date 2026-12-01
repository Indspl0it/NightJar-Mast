package dev.nightjar.mast.detection.dsl

/**
 * The names and types that the type checker accepts in guard expressions.
 */
interface GuardSchema {
    /** True when [name] is an event type that `seen` and `count` can query. */
    fun isEventType(name: String): Boolean

    /**
     * The type of the field `event.<path>` in events of [eventType], or null when that event type
     * has no such field.
     */
    fun eventFieldType(eventType: String, path: List<String>): GuardType?

    /** The type of the field `ctx.<path>`, or null when the context has no such field. */
    fun contextFieldType(path: List<String>): GuardType?

    /** True when [name] is a metric with a learned baseline. */
    fun isMetric(name: String): Boolean
}

/**
 * A [GuardSchema] that reads fixed maps.
 *
 * @property eventFields For each event type name, the type of each field path.
 * @property contextFields The type of each context field path.
 * @property metrics The metric names with a baseline.
 */
data class MapGuardSchema(
    val eventFields: Map<String, Map<List<String>, GuardType>>,
    val contextFields: Map<List<String>, GuardType> = emptyMap(),
    val metrics: Set<String> = emptySet(),
) : GuardSchema {
    override fun isEventType(name: String): Boolean = name in eventFields

    override fun eventFieldType(eventType: String, path: List<String>): GuardType? = eventFields[eventType]?.get(path)

    override fun contextFieldType(path: List<String>): GuardType? = contextFields[path]

    override fun isMetric(name: String): Boolean = name in metrics
}
