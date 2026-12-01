package dev.nightjar.mast.dal.api.provider

import kotlin.reflect.KCallable
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KProperty
import kotlin.reflect.KType

/** The eight device layer provider interfaces. */
internal val PROVIDER_INTERFACES: List<KClass<*>> = listOf(
    ObservationProvider::class,
    ModemCommandChannel::class,
    NvStore::class,
    RadioPolicyProvider::class,
    ModemInfoProvider::class,
    SimProvider::class,
    LocationControlProvider::class,
    OemExtension::class,
)

/** The value parameters of a callable, without the receiver. */
internal val KCallable<*>.valueParameters: List<KParameter>
    get() = parameters.filter { it.kind == KParameter.Kind.VALUE }

/** A type with simple class names, for example `Map<CapabilityId, Availability>`. */
internal fun KType.render(): String {
    val name = (classifier as? KClass<*>)?.simpleName ?: classifier.toString()
    val args = if (arguments.isEmpty()) {
        ""
    } else {
        arguments.joinToString(prefix = "<", postfix = ">") { it.type?.render() ?: "*" }
    }
    return name + args + if (isMarkedNullable) "?" else ""
}

/** A member signature, for example `suspend stop(): Unit` or `val backendId: String`. */
internal fun KCallable<*>.signature(): String = when (this) {
    is KProperty<*> -> "val $name: ${returnType.render()}"

    is KFunction<*> -> {
        val params = valueParameters.joinToString { "${it.name}: ${it.type.render()}" }
        (if (isSuspend) "suspend " else "") + "$name($params): ${returnType.render()}"
    }

    else -> error("Unexpected member kind: $this")
}
