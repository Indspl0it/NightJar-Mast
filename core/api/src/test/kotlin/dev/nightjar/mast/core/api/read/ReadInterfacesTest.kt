package dev.nightjar.mast.core.api.read

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.Flow
import org.junit.Test
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType

/**
 * Checks by reflection that the read package holds every read interface that the screens use,
 * and that each function returns a Flow of immutable models.
 */
class ReadInterfacesTest {

    private val interfaceNames = listOf(
        "VerdictFeed", "IncidentReader", "IncidentStream", "TimelineReader",
        "WeekSummaryReader", "TowerReader", "RadioLiveFeed", "HealthFeed", "ProtectionStateReader",
        "JournalReader", "DownloadLogReader",
    )

    private val interfaces: List<Class<*>> = interfaceNames.map { Class.forName("$PACKAGE.$it") }

    @Test
    fun theReadPackageHoldsTheElevenReadInterfaces() {
        assertThat(interfaces).hasSize(11)
        interfaces.forEach { type ->
            assertThat(type.isInterface).isTrue()
            assertThat(Modifier.isPublic(type.modifiers)).isTrue()
            assertThat(type.packageName).isEqualTo(PACKAGE)
        }
    }

    @Test
    fun everyReadFunctionReturnsAFlow() {
        interfaces.forEach { type ->
            val methods = readMethods(type)
            assertThat(methods).isNotEmpty()
            methods.forEach { method ->
                assertThat(method.returnType).isEqualTo(Flow::class.java)
                assertThat(method.genericReturnType).isInstanceOf(ParameterizedType::class.java)
            }
        }
    }

    @Test
    fun everyFlowCarriesImmutableModels() {
        val checked = mutableSetOf<Class<*>>()
        interfaces.forEach { type ->
            readMethods(type).forEach { method ->
                val element = (method.genericReturnType as ParameterizedType).actualTypeArguments.single()
                classesOf(element).forEach { requireImmutable(it, "${type.simpleName}.${method.name}", checked) }
            }
        }
        // The walk reached the models of the read package and the shared entity models.
        assertThat(checked).contains(StatusSummary::class.java)
        assertThat(checked).contains(TimelineDay::class.java)
        assertThat(checked).contains(Class.forName("dev.nightjar.mast.core.api.model.entity.JournalRecord"))
    }

    @Test
    fun theImmutabilityCheckRejectsMutableClasses() {
        val failure = runCatching { requireImmutable(MutableHolder::class.java, "test", mutableSetOf()) }
        assertThat(failure.exceptionOrNull()).isInstanceOf(AssertionError::class.java)
        val arrayFailure = runCatching { requireImmutable(ArrayHolder::class.java, "test", mutableSetOf()) }
        assertThat(arrayFailure.exceptionOrNull()).isInstanceOf(AssertionError::class.java)
    }

    /** A mutable class, to prove that the check catches it. */
    class MutableHolder(var value: Int)

    /** A class with an array field, to prove that the check catches it. */
    class ArrayHolder(val values: IntArray)

    private fun readMethods(type: Class<*>): List<Method> =
        type.declaredMethods.filter { !it.isSynthetic && !it.isBridge && !Modifier.isStatic(it.modifiers) }

    private fun classesOf(type: Type): List<Class<*>> = when (type) {
        is Class<*> -> listOf(type)
        is ParameterizedType -> classesOf(type.rawType) + type.actualTypeArguments.flatMap { classesOf(it) }
        is WildcardType -> type.upperBounds.flatMap { classesOf(it) }
        else -> throw AssertionError("A read model uses a type that the check does not know: $type")
    }

    private fun requireImmutable(type: Class<*>, path: String, checked: MutableSet<Class<*>>) {
        if (!checked.add(type)) return
        val name = type.name
        when {
            type.isArray -> throw AssertionError("$path uses an array, which is mutable: $name")
            type.isPrimitive || type.isEnum -> Unit
            name in IMMUTABLE_JDK -> Unit
            name.startsWith("java.time.") -> Unit
            // Kotlin read-only collections compile to these interfaces.
            name in READ_ONLY_COLLECTIONS -> Unit
            // Generated protobuf messages and enums have only final fields.
            name.startsWith("nightjar.contract.") -> Unit
            name.startsWith("dev.nightjar.mast.") -> requireImmutableModel(type, path, checked)
            else -> throw AssertionError("$path uses a type that is not known to be immutable: $name")
        }
    }

    private fun requireImmutableModel(type: Class<*>, path: String, checked: MutableSet<Class<*>>) {
        type.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.forEach { field ->
            if (!Modifier.isFinal(field.modifiers)) {
                throw AssertionError("$path: ${type.simpleName}.${field.name} is not final.")
            }
            classesOf(field.genericType).forEach {
                requireImmutable(it, "$path > ${type.simpleName}.${field.name}", checked)
            }
        }
        type.methods.filter { !Modifier.isStatic(it.modifiers) && it.parameterCount == 1 }.forEach { method ->
            if (SETTER.matches(method.name)) {
                throw AssertionError("$path: ${type.simpleName} has a setter: ${method.name}")
            }
        }
    }

    private companion object {
        const val PACKAGE = "dev.nightjar.mast.core.api.read"
        val SETTER = Regex("^set[A-Z].*")
        val IMMUTABLE_JDK = setOf(
            "java.lang.String", "java.lang.Boolean", "java.lang.Integer", "java.lang.Long",
            "java.lang.Double", "java.lang.Float", "java.lang.Short", "java.lang.Byte",
        )
        val READ_ONLY_COLLECTIONS = setOf("java.util.List", "java.util.Set", "java.util.Map", "java.util.Collection")
    }
}
