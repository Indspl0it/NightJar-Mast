package dev.nightjar.mast.quality.static.privacy

import com.android.tools.smali.dexlib2.HiddenApiRestriction
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.ExceptionHandler
import com.android.tools.smali.dexlib2.iface.Field
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.MethodImplementation
import com.android.tools.smali.dexlib2.iface.MethodParameter
import com.android.tools.smali.dexlib2.iface.TryBlock
import com.android.tools.smali.dexlib2.iface.debug.DebugItem
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertFailsWith

class ApkEgressScanTest {

    @get:Rule
    val temp = TemporaryFolder()

    // The real release APK.

    @Test
    fun `the release APK has no egress outside the downloader and no tracking SDK`() {
        val apk = builtApk(APK_ENV, "release")
        // The APK exists only after assembleRelease. Without it the scan cannot decide, so the test
        // is reported as skipped, never as passed.
        assumeTrue("No release APK. Run assembleRelease or set $APK_ENV.", apk != null)
        val content = ApkEgressScan.readApk(apk!!)
        // R8 minified this APK, so the classes that R8 made are left out. The debug APK test below
        // checks the full rule on the same code before R8.
        val findings = ApkEgressScan.coverageFindings(content) +
            ApkEgressScan.egressFindings(content, minified = true) + ApkEgressScan.sdkFindings(content)
        assertWithMessage("Release APK problems:\n" + findings.joinToString("\n")).that(findings).isEmpty()
    }

    @Test
    fun `the debug APK has no egress outside the downloader and no tracking SDK`() {
        val apk = builtApk(DEBUG_APK_ENV, "debug")
        assumeTrue("No debug APK. Run assembleDebug or set $DEBUG_APK_ENV.", apk != null)
        val content = ApkEgressScan.readApk(apk!!)
        val findings = ApkEgressScan.coverageFindings(content) + ApkEgressScan.egressFindings(content) +
            ApkEgressScan.sdkFindings(content)
        assertWithMessage("Debug APK problems:\n" + findings.joinToString("\n")).that(findings).isEmpty()
    }

    // Seeded dex code.

    @Test
    fun `a seeded HttpURLConnection call outside the downloader fails`() {
        val apk = apkOf(
            dexOf(
                classCalling("dev.nightjar.mast.downloader.Fetch", "java.net.HttpURLConnection", "connect"),
                classCalling("dev.nightjar.mast.app.Leak", "java.net.HttpURLConnection", "connect"),
            ),
        )
        val content = ApkEgressScan.readApk(apk)
        assertThat(content.classes).containsAtLeast("dev.nightjar.mast.downloader.Fetch", "dev.nightjar.mast.app.Leak")
        val findings = ApkEgressScan.egressFindings(content)
        assertThat(findings).hasSize(1)
        assertThat(findings.single()).contains("dev.nightjar.mast.app.Leak uses java.net.HttpURLConnection")
    }

    @Test
    fun `references in every dex file of the APK are read`() {
        val apk = apkOf(
            dexOf(classCalling("dev.nightjar.mast.downloader.Fetch", "okhttp3.OkHttpClient", "newCall")),
            dexOf(classCalling("dev.nightjar.mast.recorder.Up", "java.net.Socket", "connect")),
        )
        val findings = ApkEgressScan.egressFindings(ApkEgressScan.readApk(apk))
        assertThat(findings.single()).contains("dev.nightjar.mast.recorder.Up")
    }

    @Test
    fun `allowed libraries pass, an unknown library with network code fails`() {
        val content = ApkEgressScan.readDex(
            dexOf(
                classCalling("okhttp3.internal.connection.RealConnection", "java.net.Socket", "connect"),
                classCalling("okio.SocketAsyncTimeout", "java.net.Socket", "close"),
                classCalling("com.example.tracker.Beacon", "java.net.DatagramSocket", "send"),
            ),
        )
        assertThat(ApkEgressScan.egressFindings(content).single()).contains("com.example.tracker.Beacon")
    }

    @Test
    fun `classes that R8 made are left out of a minified APK only`() {
        val merged = "kotlin.text.Regex\$\$ExternalSyntheticLambda0"
        val refs = listOf(
            DexRef(merged, "okhttp3.internal.http2.Http2Connection", null),
            DexRef("dev.nightjar.mast.app.A", "okhttp3.Handshake\$\$ExternalSyntheticLambda0", "<init>"),
            DexRef("dev.nightjar.mast.app.Leak", "okhttp3.OkHttpClient", "newCall"),
        )
        val content = DexContent(emptySet(), refs)
        assertThat(ApkEgressScan.egressFindings(content, minified = true).map { it.substringBefore(" uses") })
            .containsExactly("dev.nightjar.mast.app.Leak")
        assertThat(ApkEgressScan.egressFindings(content).map { it.substringBefore(" uses") })
            .containsExactly(merged, "dev.nightjar.mast.app.A", "dev.nightjar.mast.app.Leak")
    }

    @Test
    fun `an unused library helper is allowed only before R8`() {
        val refs = listOf(
            DexRef("kotlin.io.TextStreamsKt", "java.net.URL", "openStream"),
            DexRef("androidx.core.net.DatagramSocketWrapper\$Impl", "java.net.DatagramSocket", null),
            DexRef("kotlin.io.TextStreamsKtOther", "java.net.URL", "openStream"),
        )
        val content = DexContent(emptySet(), refs)
        assertThat(ApkEgressScan.egressFindings(content).single()).contains("kotlin.io.TextStreamsKtOther")
        assertThat(ApkEgressScan.egressFindings(content, minified = true)).hasSize(3)
    }

    @Test
    fun `the HTTP module of the map library is an allowed library`() {
        val refs = listOf(
            DexRef("org.maplibre.android.module.http.HttpRequestImpl", "okhttp3.OkHttpClient", "newCall"),
            DexRef("org.maplibre.android.maps.MapView", "okhttp3.OkHttpClient", "newCall"),
        )
        assertThat(ApkEgressScan.egressFindings(DexContent(emptySet(), refs)).single())
            .contains("org.maplibre.android.maps.MapView")
    }

    @Test
    fun `URL is a value, only its connection methods count`() {
        val refs = listOf(
            DexRef("dev.nightjar.mast.app.A", "java.net.URL", "<init>"),
            DexRef("dev.nightjar.mast.app.A", "java.net.URL", "getHost"),
            DexRef("dev.nightjar.mast.app.B", "java.net.URL", "openConnection"),
            DexRef("dev.nightjar.mast.app.C", "java.net.URLDecoder", "decode"),
            DexRef("dev.nightjar.mast.app.D", "java.net.Socket\$1", "run"),
            DexRef("dev.nightjar.mast.app.E", "java.net.SocketTimeoutException", null),
        )
        val findings = ApkEgressScan.egressFindings(DexContent(emptySet(), refs))
        assertThat(findings.map { it.substringBefore(" uses") })
            .containsExactly("dev.nightjar.mast.app.B", "dev.nightjar.mast.app.D")
    }

    @Test
    fun `a denied SDK class fails`() {
        val content = ApkEgressScan.readDex(
            dexOf(
                classCalling("com.google.firebase.analytics.FirebaseAnalytics", "java.lang.Object", "hashCode"),
                classCalling("dev.nightjar.mast.downloader.Fetch", "java.lang.Object", "hashCode"),
            ),
        )
        assertThat(ApkEgressScan.sdkFindings(content).single()).contains("com.google.firebase.")
        val clean = DexContent(setOf("com.google.android.material.Button", "io.sentryless.X"), emptyList())
        assertThat(ApkEgressScan.sdkFindings(clean)).isEmpty()
    }

    @Test
    fun `an obfuscated APK or one without the downloader cannot be checked`() {
        val obfuscated = DexContent(setOf("a.b.c"), emptyList())
        assertThat(ApkEgressScan.coverageFindings(obfuscated).single()).contains("obfuscated")
        assertThat(ApkEgressScan.coverageFindings(DexContent(setOf("dev.nightjar.mast.app.A"), emptyList())).single())
            .contains("No downloader class")
        val ours = DexContent(setOf("dev.nightjar.mast.downloader.F"), emptyList())
        assertThat(ApkEgressScan.coverageFindings(ours)).isEmpty()
    }

    @Test
    fun `an APK without dex code, or a file that is not a zip, is an error`() {
        val empty = temp.newFile("empty.apk")
        ZipOutputStream(empty.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(byteArrayOf(1))
            zip.closeEntry()
        }
        assertFailsWith<java.io.IOException> { ApkEgressScan.readApk(empty) }
        val text = temp.newFile("text.apk").apply { writeText("not a zip") }
        assertFailsWith<java.io.IOException> { ApkEgressScan.readApk(text) }
    }

    @Test
    fun `class names come from descriptors`() {
        assertThat(ApkEgressScan.className("Ljava/net/Socket;")).isEqualTo("java.net.Socket")
        assertThat(ApkEgressScan.className("[[Lokhttp3/Call;")).isEqualTo("okhttp3.Call")
        assertThat(ApkEgressScan.className("I")).isEqualTo("I")
    }

    // Helpers.

    /** The APK that the environment variable [env] names, or the one in the output folder of [variant]. */
    private fun builtApk(env: String, variant: String): File? {
        System.getenv(env)?.takeIf { it.isNotBlank() }?.let { path ->
            return File(path).takeIf { it.isFile }
        }
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        val outputs = File(dir ?: return null, "app/build/outputs/apk/$variant")
        return outputs.listFiles { file -> file.extension == "apk" }?.minByOrNull { it.name }
    }

    /** A class with one static method that calls [owner].[name]() and returns. */
    private fun classCalling(className: String, owner: String, name: String): ClassDef {
        val target = ImmutableMethodReference("L${owner.replace('.', '/')};", name, listOf<String>(), "V")
        val instructions: Iterable<Instruction> = listOf(
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, target),
            ImmutableInstruction10x(Opcode.RETURN_VOID),
        )
        val tries: List<TryBlock<out ExceptionHandler>> = emptyList()
        val debug: Iterable<DebugItem> = emptyList()
        val implementation: MethodImplementation = ImmutableMethodImplementation(0, instructions, tries, debug)
        val type = "L${className.replace('.', '/')};"
        val parameters: Iterable<MethodParameter> = emptyList()
        val annotations: Set<Annotation> = emptySet()
        val restrictions: Set<HiddenApiRestriction> = emptySet()
        val method: Method =
            ImmutableMethod(type, "run", parameters, "V", PUBLIC_STATIC, annotations, restrictions, implementation)
        val classAnnotations: Collection<Annotation> = emptyList()
        val fields: Iterable<Field> = emptyList()
        val methods: Iterable<Method> = listOf(method)
        return ImmutableClassDef(
            type,
            PUBLIC,
            "Ljava/lang/Object;",
            listOf<String>(),
            null,
            classAnnotations,
            fields,
            methods,
        )
    }

    private fun dexOf(vararg classes: ClassDef): ByteArray {
        val defs: Collection<ClassDef> = classes.toList()
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), defs))
        return store.data
    }

    private fun apkOf(vararg dexFiles: ByteArray): File {
        val apk = temp.newFile("seed-${dexFiles.size}-${System.nanoTime()}.apk")
        ZipOutputStream(apk.outputStream()).use { zip ->
            dexFiles.forEachIndexed { index, bytes ->
                zip.putNextEntry(ZipEntry(if (index == 0) "classes.dex" else "classes${index + 1}.dex"))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return apk
    }

    private companion object {
        const val APK_ENV = "NIGHTJAR_RELEASE_APK"
        const val DEBUG_APK_ENV = "NIGHTJAR_DEBUG_APK"
        const val PUBLIC = 0x0001
        const val PUBLIC_STATIC = 0x0009
    }
}
