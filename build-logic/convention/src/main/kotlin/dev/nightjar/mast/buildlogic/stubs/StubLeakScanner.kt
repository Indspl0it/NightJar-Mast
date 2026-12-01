package dev.nightjar.mast.buildlogic.stubs

import java.io.File
import java.util.zip.ZipFile

/** Finds stub classes inside an APK, and the stub packages inside stub sources. */
internal object StubLeakScanner {
    private val DEX_ENTRY = Regex("""classes\d*\.dex""")
    private val PACKAGE_LINE = Regex("""^\s*package\s+([\w.]+)""", RegexOption.MULTILINE)

    /** The package named by a Java or Kotlin source, or null for the default package. */
    fun packageOf(source: String): String? = PACKAGE_LINE.find(source)?.groupValues?.get(1)

    /** The smallest set of packages that covers [packages]: a package inside another one is dropped. */
    fun prefixes(packages: Collection<String>): List<String> {
        val sorted = packages.toSortedSet().toList()
        return sorted.filter { candidate ->
            sorted.none { other -> other != candidate && candidate.startsWith("$other.") }
        }
    }

    /** True when [className] sits in one of [prefixes], or in a package below one of them. */
    fun isStubClass(className: String, prefixes: Collection<String>): Boolean =
        prefixes.any { className.startsWith("$it.") }

    /** The classes in [dex] that belong to one of [prefixes]. */
    fun leaksInDex(dex: ByteArray, prefixes: Collection<String>): List<String> =
        DexClasses.definedClasses(dex).filter { isStubClass(it, prefixes) }

    /** The stub classes in the `classes*.dex` files of [apk], as `entry: class` lines. */
    fun leaksInApk(apk: File, prefixes: Collection<String>): List<String> = ZipFile(apk).use { zip ->
        zip.entries().asSequence()
            .filter { !it.isDirectory && DEX_ENTRY.matches(it.name) }
            .flatMap { entry ->
                val dex = zip.getInputStream(entry).use { it.readBytes() }
                val leaks = try {
                    leaksInDex(dex, prefixes)
                } catch (error: IllegalArgumentException) {
                    throw IllegalArgumentException("${apk.name}: ${entry.name} cannot be read. ${error.message}", error)
                }
                leaks.map { "${entry.name}: $it" }
            }
            .toList()
    }
}
