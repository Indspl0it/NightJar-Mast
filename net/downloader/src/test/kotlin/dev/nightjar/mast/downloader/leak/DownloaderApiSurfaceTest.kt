package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.audit.RequestAuditor
import org.junit.Test
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import java.net.JarURLConnection
import java.net.URL
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The downloader takes no cell observation, location or identifier value through any method or
 * constructor, so no caller can hand it a value to put into a request. The test reads every class of
 * the module's main code and checks every method and constructor that is not private, also the
 * type arguments of generic parameters (lists, maps, function types).
 */
class DownloaderApiSurfaceTest {

    @Test
    fun noMethodOrConstructorAcceptsACellLocationOrIdentifierType() {
        val classes = mainClasses()
        val names = classes.map { it.name }.toSet()
        // The scan must see the module's code, or it proves nothing.
        assertTrue(RequestAuditor::class.java.name in names, "the scan did not find the request auditor")
        assertTrue(SensitiveLeakScanner::class.java.name in names, "the scan did not find the leak scanner")

        val offences = ArrayList<String>()
        for (type in classes) {
            val members: List<Executable> = type.declaredMethods.toList() + type.declaredConstructors.toList()
            for (member in members) {
                if (member.isSynthetic || Modifier.isPrivate(member.modifiers)) continue
                val forbidden = member.genericParameterTypes.flatMap { rawTypesOf(it) }.firstOrNull(::isForbidden)
                if (forbidden != null) offences += "${type.name}.${nameOf(member)} accepts ${forbidden.name}"
            }
        }
        if (offences.isNotEmpty()) fail(offences.joinToString(separator = "\n"))
    }

    @Test
    fun forbiddenTypesAreRecognized() {
        assertTrue(isForbidden(Class.forName("dev.nightjar.mast.store.api.CellRow")))
        assertTrue(isForbidden(Class.forName("dev.nightjar.mast.store.api.LocationFixRow")))
        assertTrue(!isForbidden(String::class.java))
        val listOfRows = Holder::class.java.declaredMethods.single { it.name == "rows" }.genericParameterTypes.single()
        assertTrue(rawTypesOf(listOfRows).any(::isForbidden), "a type argument must be checked too")
    }

    @Suppress("unused")
    private class Holder {
        fun rows(rows: List<dev.nightjar.mast.store.api.CellRow>) = rows.size
    }

    private fun nameOf(member: Executable): String = if (member is Constructor<*>) "<init>" else member.name

    /** The classes and the type arguments that [type] names, at any depth. */
    private fun rawTypesOf(type: Type): List<Class<*>> = when (type) {
        is Class<*> -> if (type.isArray) type.componentType?.let { rawTypesOf(it) }.orEmpty() else listOf(type)
        is ParameterizedType -> rawTypesOf(type.rawType) + type.actualTypeArguments.flatMap { rawTypesOf(it) }
        is WildcardType -> (type.upperBounds + type.lowerBounds).flatMap { rawTypesOf(it) }
        is GenericArrayType -> rawTypesOf(type.genericComponentType)
        is TypeVariable<*> -> type.bounds.flatMap { rawTypesOf(it) }
        else -> emptyList()
    }

    private fun isForbidden(type: Class<*>): Boolean {
        val name = type.name
        return name in FORBIDDEN_NAMES ||
            FORBIDDEN_PREFIXES.any { name.startsWith(it) } ||
            FORBIDDEN_SIMPLE_NAMES.any { type.simpleName == it }
    }

    /** Every class of the downloader's main code, without the test classes. */
    private fun mainClasses(): List<Class<*>> {
        val loader = javaClass.classLoader
        val testRoot = javaClass.protectionDomain?.codeSource?.location
        val names = LinkedHashSet<String>()
        for (url in loader?.getResources(PACKAGE_PATH)?.toList().orEmpty()) {
            if (url == null || sameRoot(url, testRoot)) continue
            names += classNamesAt(url)
        }
        return names.mapNotNull { name ->
            runCatching { Class.forName(name, false, loader) }.getOrNull()
        }.filter { it.protectionDomain?.codeSource?.location != testRoot }
    }

    private fun sameRoot(url: URL, testRoot: URL?): Boolean =
        testRoot != null && url.toString().startsWith(testRoot.toString())

    private fun classNamesAt(url: URL): List<String> = when (url.protocol) {
        "file" -> {
            val dir = File(url.toURI())
            val base = dir.absolutePath.removeSuffix(PACKAGE_PATH.replace('/', File.separatorChar))
            dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.map { file ->
                file.absolutePath.removePrefix(
                    base,
                ).removeSuffix(".class").replace(File.separatorChar, '.').trimStart('.')
            }.toList()
        }

        "jar" -> {
            val connection = url.openConnection() as JarURLConnection
            connection.useCaches = false
            connection.jarFile.use { jar ->
                jar.entries().asSequence()
                    .map { it.name }
                    .filter { it.startsWith(PACKAGE_PATH) && it.endsWith(".class") }
                    .map { it.removeSuffix(".class").replace('/', '.') }
                    .toList()
            }
        }

        else -> emptyList()
    }

    private companion object {
        const val PACKAGE_PATH = "dev/nightjar/mast/downloader"

        /** Cell, location and subscriber types of the store, the contract and Android. */
        val FORBIDDEN_NAMES = setOf(
            "dev.nightjar.mast.store.api.CellRow",
            "dev.nightjar.mast.store.api.CellSightingRow",
            "dev.nightjar.mast.store.api.CellSampleRow",
            "dev.nightjar.mast.store.api.NeighbourReportRow",
            "dev.nightjar.mast.store.api.SibNeighbourListRow",
            "dev.nightjar.mast.store.api.LocationFixRow",
            "android.location.Location",
            "android.telephony.CellInfo",
            "android.telephony.CellIdentity",
            "android.telephony.SubscriptionInfo",
        )

        /** Every type of the event contract (cell observations and their parts). */
        val FORBIDDEN_PREFIXES = listOf("nightjar.contract.", "android.telephony.Cell")

        /** Types named like a cell observation or an identifier, wherever they come from. */
        val FORBIDDEN_SIMPLE_NAMES =
            setOf("CellObserved", "CellKey", "Imsi", "Imei", "Iccid", "Msisdn", "SimInfo", "LatLng")
    }
}
