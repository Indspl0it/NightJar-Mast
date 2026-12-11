package dev.nightjar.mast.quality.static.privacy

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.util.ExceptionWithContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** One reference from the code of [caller] to [target] (a class name), member [member] or null for a type. */
internal data class DexRef(val caller: String, val target: String, val member: String?)

/** What the scan read from an APK: every class name and every method and type reference. */
internal data class DexContent(val classes: Set<String>, val refs: List<DexRef>)

/**
 * Scans the dex code of the release APK for network egress and for tracking SDKs.
 *
 * - [egressFindings]: every reference to an HTTP client or socket API comes from the downloader
 *   package. Our own code (`dev.nightjar.`) outside the downloader fails. A library class may
 *   reference such an API only when its package is in [LIBRARY_ALLOWANCES] (the HTTP client that
 *   the downloader uses, and its I/O library). Any other library reference fails, so a new
 *   library with network code needs a review.
 * - [sdkFindings]: no class of an analytics, crash-reporting or ads SDK is present.
 *
 * R8 merges small classes that it makes itself (lambda and outline classes) across packages. The
 * name of such a class in a minified APK does not tell whose code it holds, so the scan of a
 * minified APK leaves these classes out ([isR8Synthetic]). The debug APK is not minified: its names
 * are true and it holds all the code, so the full rule is checked there.
 *
 * Class names are compared as written in the dex. An APK whose names are obfuscated, or which has
 * no downloader class, cannot be checked and fails ([coverageFindings]).
 */
internal object ApkEgressScan {
    const val DOWNLOADER_PACKAGE: String = "dev.nightjar.mast.downloader."
    const val OUR_PREFIX: String = "dev.nightjar."
    const val MAX_DEX_ENTRIES: Int = 200
    const val MAX_DEX_BYTES: Long = 256L * 1024 * 1024

    /** Network API classes and packages (a trailing dot means the whole package). */
    val NETWORK_APIS: List<String> = listOf(
        "okhttp3.", "io.ktor.client.", "retrofit2.", "org.chromium.net.", "com.android.volley.",
        "org.apache.http.client.", "org.apache.hc.client5.", "android.net.http.", "java.net.http.",
        "java.net.Socket", "java.net.ServerSocket", "java.net.DatagramSocket", "java.net.MulticastSocket",
        "java.net.HttpURLConnection", "javax.net.ssl.HttpsURLConnection", "javax.net.SocketFactory",
        "javax.net.ssl.SSLSocketFactory", "javax.net.ServerSocketFactory", "javax.net.ssl.SSLServerSocketFactory",
        "java.nio.channels.SocketChannel", "java.nio.channels.ServerSocketChannel", "java.nio.channels.DatagramChannel",
    )

    /** The mark in the name of a class that R8 or D8 made. */
    private const val SYNTHETIC_MARKER: String = "\$\$ExternalSynthetic"

    /**
     * Helper classes of the Kotlin and AndroidX libraries that name a socket or a URL stream and that
     * the app does not call: a socket tag wrapper, a text reader for a URL, a service file reader. R8
     * removes them from the release APK, so they are allowed only in an APK that is not minified. The
     * release scan has no such allowance and fails if one of them stays.
     */
    val UNUSED_LIBRARY_HELPERS: List<String> = listOf(
        "androidx.core.net.DatagramSocketWrapper",
        "kotlin.io.TextStreamsKt",
        "kotlinx.coroutines.internal.FastServiceLoader",
    )

    /** Packages of the platform class stubs that the build tools add to a dex file. */
    val PLATFORM_STUBS: List<String> = listOf("java.", "javax.", "jdk.", "sun.")

    /** `java.net.URL` is a value type. Only these methods open a connection. */
    val URL_CONNECT_METHODS: Set<String> = setOf("openConnection", "openStream")

    /** Analytics, crash-reporting and ads SDK packages that must not be in the APK. */
    val DENIED_SDKS: List<String> = listOf(
        "com.google.firebase.", "com.google.android.gms.analytics.", "io.sentry.", "com.crashlytics.",
        "com.bugsnag.", "com.facebook.", "com.appsflyer.", "com.mixpanel.",
    )

    /**
     * Library packages that may hold network code: the HTTP client of the downloader and the I/O
     * library it uses. Our code reaches them only from the downloader, which the egress rule checks.
     * The map library has its own HTTP module on the same client; the map draws from files on the
     * phone.
     */
    val LIBRARY_ALLOWANCES: List<String> = listOf("okhttp3.", "okio.", "org.maplibre.android.module.http.")

    /** Reads every `classes*.dex` entry of [apk]. */
    fun readApk(apk: File): DexContent {
        val classes = mutableSetOf<String>()
        val refs = mutableListOf<DexRef>()
        ZipFile(apk).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { !it.isDirectory && Regex("""^classes\d*\.dex$""").matches(it.name) }
                .toList()
            if (entries.isEmpty()) throw IOException("${apk.name} has no classes.dex")
            if (entries.size > MAX_DEX_ENTRIES) {
                throw IOException("${apk.name} has more than $MAX_DEX_ENTRIES dex files")
            }
            for (entry in entries) {
                if (entry.size > MAX_DEX_BYTES) throw IOException("${entry.name} is larger than $MAX_DEX_BYTES bytes")
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                val content = readDex(bytes)
                classes += content.classes
                refs += content.refs
            }
        }
        return DexContent(classes, refs)
    }

    /** Reads the classes and references of one dex file. */
    fun readDex(bytes: ByteArray): DexContent {
        val dex = DexBackedDexFile(Opcodes.getDefault(), bytes)
        val classes = mutableSetOf<String>()
        val refs = mutableListOf<DexRef>()
        for (classDef in dex.classes) {
            val caller = className(classDef.type)
            classes += caller
            for (method in classDef.methods) {
                val implementation = method.implementation ?: continue
                try {
                    for (instruction in implementation.instructions) {
                        if (instruction !is ReferenceInstruction) continue
                        when (val reference = instruction.reference) {
                            is MethodReference ->
                                refs += DexRef(caller, className(reference.definingClass), reference.name)
                            is TypeReference -> refs += DexRef(caller, className(reference.type), null)
                            else -> Unit
                        }
                    }
                } catch (e: ExceptionWithContext) {
                    // The build tools add stubs of platform classes with code that the reader refuses.
                    // A stub of a platform class is not app or library code. Any other class must be read.
                    if (PLATFORM_STUBS.none { caller.startsWith(it) }) throw IOException("$caller cannot be read", e)
                }
            }
        }
        return DexContent(classes, refs)
    }

    /** `Lcom/x/Y;` gives `com.x.Y`. Array descriptors give their element class. */
    fun className(descriptor: String): String {
        val element = descriptor.trimStart('[')
        return if (element.startsWith("L") && element.endsWith(";")) {
            element.substring(1, element.length - 1).replace('/', '.')
        } else {
            element
        }
    }

    /** True for a class that R8 or D8 made, for example `a.B$$ExternalSyntheticLambda0`. */
    fun isR8Synthetic(name: String): Boolean = name.contains(SYNTHETIC_MARKER)

    /** True for a class of [UNUSED_LIBRARY_HELPERS] or a class nested in one. */
    fun isUnusedHelper(name: String): Boolean =
        UNUSED_LIBRARY_HELPERS.any { name == it || name.startsWith("$it$") }

    /** The network API that [ref] uses, or null. */
    fun networkApi(ref: DexRef): String? {
        if (ref.target == "java.net.URL") {
            return if (ref.member in URL_CONNECT_METHODS) "java.net.URL.${ref.member}" else null
        }
        return NETWORK_APIS.firstOrNull { api ->
            if (api.endsWith(".")) {
                ref.target.startsWith(api)
            } else {
                ref.target == api || ref.target.startsWith(api + "\$")
            }
        }
    }

    /**
     * The classes that use a network API against the rule. With [minified] true, references from
     * and to the classes that R8 made are left out, because R8 merged them across packages.
     */
    fun egressFindings(content: DexContent, minified: Boolean = false): List<String> {
        val bad = sortedMapOf<String, MutableSet<String>>()
        for (ref in content.refs) {
            if (minified && (isR8Synthetic(ref.caller) || isR8Synthetic(ref.target))) continue
            val api = networkApi(ref) ?: continue
            val allowed = when {
                ref.caller.startsWith(DOWNLOADER_PACKAGE) -> true
                ref.caller.startsWith(OUR_PREFIX) -> false
                else -> LIBRARY_ALLOWANCES.any { ref.caller.startsWith(it) } ||
                    (!minified && isUnusedHelper(ref.caller))
            }
            if (!allowed) bad.getOrPut(ref.caller) { sortedSetOf() } += api
        }
        return bad.map { (caller, apis) ->
            val shown = apis.take(2).joinToString(", ") + if (apis.size > 2) " and ${apis.size - 2} more" else ""
            "$caller uses $shown. Only $DOWNLOADER_PACKAGE* may use network APIs"
        }
    }

    fun sdkFindings(content: DexContent): List<String> =
        DENIED_SDKS.mapNotNull { prefix ->
            val found = content.classes.filter { it.startsWith(prefix) }.sorted()
            if (found.isEmpty()) {
                null
            } else {
                "${found.size} classes of the denied SDK package $prefix, for example ${found.first()}"
            }
        }

    fun coverageFindings(content: DexContent): List<String> = buildList {
        if (content.classes.none { it.startsWith(OUR_PREFIX) }) {
            add(
                "No dev.nightjar class in the APK. The names are obfuscated or the APK is not ours, " +
                    "so it cannot be checked",
            )
        } else if (content.classes.none { it.startsWith(DOWNLOADER_PACKAGE) }) {
            add("No downloader class in the APK, so the egress rule cannot be checked")
        }
    }
}
