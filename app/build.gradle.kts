// The NightJar Mast app shell. It wires every module together.

import com.android.build.api.variant.BuildConfigField
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    alias(libs.plugins.nightjar.android.application)
    // The record and verify tasks of the shell and help screenshot tests.
    alias(libs.plugins.roborazzi)
}

/**
 * Copies the offline help into a generated assets folder:
 * - docs/user/<page>.md to help/user/<page>.md (top-level Markdown files only),
 * - docs/compat/matrix.md to help/compat/matrix.md,
 * - each PNG, JPEG or WebP image that a user page links to help/images/<repository path>.
 *
 * Only these files are copied. An image link that leaves the repository, or that is not an
 * image, is ignored. A missing image is ignored too: the viewer shows its alt text. The output
 * depends only on the input files, so the task is reproducible.
 */
abstract class BundleHelpDocs : DefaultTask() {
    @get:Internal
    abstract val repoRoot: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val pages: ConfigurableFileCollection

    @get:InputFile
    @get:org.gradle.api.tasks.Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val compatMatrix: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val images: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun bundle() {
        val root = repoRoot.get().asFile.canonicalFile
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val help = File(out, "help")
        pages.files.sortedBy { it.name }.forEach { copy(it, File(help, "user/${it.name}")) }
        compatMatrix.orNull?.asFile?.takeIf { it.isFile }?.let { copy(it, File(help, "compat/matrix.md")) }
        images.files.sortedBy { it.path }.forEach { image ->
            val relative = image.canonicalFile.relativeTo(root).invariantSeparatorsPath
            copy(image, File(help, "images/$relative"))
        }
    }

    private fun copy(from: File, to: File) {
        to.parentFile.mkdirs()
        Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private val IMAGE_LINK = Regex("""!\[[^\]\n]*]\(([^)\s]+)\)""")
        private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

        /** The existing images inside [root] that the Markdown [pages] link to, in a stable order. */
        fun linkedImages(root: File, pages: Collection<File>): List<File> {
            val canonicalRoot = root.canonicalFile
            return pages.sortedBy { it.name }.flatMap { page ->
                IMAGE_LINK.findAll(page.readText()).mapNotNull { match ->
                    val target = match.groupValues[1].substringBefore('#').substringBefore('?')
                    if (target.contains(':') || target.startsWith("/") || target.contains('\\')) return@mapNotNull null
                    val file = File(page.parentFile, target).canonicalFile
                    val inside = file.toPath().startsWith(canonicalRoot.toPath())
                    file.takeIf { inside && it.isFile && it.extension.lowercase() in IMAGE_EXTENSIONS }
                }.toList()
            }.distinct()
        }
    }
}

val repoRootDir: Directory = rootProject.layout.projectDirectory
val helpPages = repoRootDir.dir("docs/user").asFileTree.matching { include("*.md") }

val bundleHelpDocs = tasks.register<BundleHelpDocs>("bundleHelpDocs") {
    repoRoot.set(repoRootDir)
    pages.from(helpPages)
    compatMatrix.set(repoRootDir.file("docs/compat/matrix.md").takeIf { it.asFile.isFile })
    images.from(providers.provider { BundleHelpDocs.linkedImages(repoRootDir.asFile, helpPages.files) })
    outputDir.set(layout.buildDirectory.dir("generated/helpAssets"))
}

/**
 * Puts the boot module into a generated assets folder for the one-tap installer:
 * - module/nightjar-mast.zip: the zip of the boot module packaging (:module:zip), which stages
 *   the module/ folder with its scripts, module.prop and the bridge binaries;
 * - module/nightjar-mast.zip.sha256: the sha256 of that zip, computed here from the copied bytes,
 *   in sha256sum format.
 * Nothing of it is committed: both files are made at build time.
 */
abstract class BundleBootModule : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val moduleZip: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun bundle() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val folder = File(out, "module").apply { mkdirs() }
        val zip = File(folder, ZIP_NAME)
        moduleZip.get().asFile.copyTo(zip, overwrite = true)
        val digest = MessageDigest.getInstance("SHA-256")
        zip.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        File(folder, "$ZIP_NAME.sha256").writeText("$sha  $ZIP_NAME\n")
    }

    companion object {
        const val ZIP_NAME = "nightjar-mast.zip"
    }
}

// The module of a debug app holds the debug bridge, and the module of any other build type holds the
// release bridge. Each pins the data key of its own build type (see :module package.gradle.kts).
val bundleBootModule = tasks.register<BundleBootModule>("bundleBootModule") {
    dependsOn(":module:zip")
    moduleZip.set(repoRootDir.file("module/build/module/out/nightjar-mast-module.zip"))
    outputDir.set(layout.buildDirectory.dir("generated/moduleAssets"))
}

val bundleBootModuleRelease = tasks.register<BundleBootModule>("bundleBootModuleRelease") {
    dependsOn(":module:zipRelease")
    moduleZip.set(repoRootDir.file("module/build/module/release/out/nightjar-mast-module.zip"))
    outputDir.set(layout.buildDirectory.dir("generated/moduleAssetsRelease"))
}

// Database encryption (BuildConfig.DB_ENCRYPTION). Every build type except debug always encrypts: the
// property below cannot turn it off there. A debug build leaves the database as a plain SQLite file by
// default, so a developer can read it with the sqlite3 tool; set nightjar.debugDbEncryption=true (in
// ~/.gradle/gradle.properties, or -Pnightjar.debugDbEncryption=true) to encrypt a debug build too.
// A file of the other mode is moved aside at the next start, never deleted (see DatabaseModeGuard).
val debugDbEncryption = providers.gradleProperty("nightjar.debugDbEncryption").orElse("false").get().toBoolean()

androidComponents {
    onVariants { variant ->
        val encrypt = variant.buildType != "debug" || debugDbEncryption
        variant.buildConfigFields?.put(
            "DB_ENCRYPTION",
            BuildConfigField("boolean", encrypt.toString(), "false only for a debug build with plain database"),
        )
        variant.sources.assets?.addGeneratedSourceDirectory(bundleHelpDocs, BundleHelpDocs::outputDir)
        val moduleTask = if (variant.buildType == "debug") bundleBootModule else bundleBootModuleRelease
        variant.sources.assets?.addGeneratedSourceDirectory(moduleTask, BundleBootModule::outputDir)
    }
}

android {
    defaultConfig {
        // Without these two the package has no version name, and the evidence export wrote
        // "unknown" as the app version.
        // One source with the boot module: nightjar.versionName and nightjar.versionCode in gradle.properties.
        versionCode = providers.gradleProperty("nightjar.versionCode").get().toInt()
        versionName = providers.gradleProperty("nightjar.versionName").get()
        // Only the ABIs that have the root bridge. The app is useless on an ABI without it, so no
        // other native library (maps, database) ships for one. Same property as the bridge build.
        ndk {
            providers.gradleProperty("nightjar.bridge.abis").orElse("arm64-v8a").get()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .forEach { abiFilters += it }
        }
    }
    // The app text is English only. Libraries bring their own text in about 80 languages, and
    // the filter leaves those translations out of the APK.
    androidResources {
        localeFilters += "en"
    }
    // R8 removes unused library code from the release-like builds. The rules keep the code of the
    // app whole and unrenamed (see proguard-rules.pro). Resources stay unshrunk: detector files
    // name strings as text, and the shrinker cannot see those uses.
    buildTypes.configureEach {
        if (name != "debug") {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    packaging {
        jniLibs {
            // The root bridge and probe ship as lib/<abi>/lib*.so but are executables. The package
            // manager must extract them into nativeLibraryDir (legacy packaging), and the build must
            // not strip them, because the launcher checks their sha256 from the bridge BuildConfig.
            useLegacyPackaging = true
            keepDebugSymbols += setOf("**/libnjbridge.so", "**/libnjprobe.so")
        }
    }
}

// Pipeline micro-benchmarks. They live in the JVM unit-test set in the package below, and only the
// nightjarPerf task runs them (the nightly workflow calls it). Every other test task leaves the
// package out, so the unit tests and the full check stay fast. Results: build/reports/perf.
val perfTestPattern = "dev/nightjar/mast/perf/**"

tasks.withType<Test>().configureEach {
    if (name != "nightjarPerf") exclude(perfTestPattern)
}

tasks.register<Test>("nightjarPerf") {
    group = "verification"
    description = "Runs the JVM micro-benchmarks of the bus, the analyzer runtime and the correlator."
    // Reuse the class folders and the class path of the debug unit tests. A plain provider, not a
    // map of the task provider, so this task does not run the unit tests first.
    val unitTests = tasks.named<Test>("testDebugUnitTest")
    testClassesDirs = files(providers.provider { unitTests.get().testClassesDirs })
    classpath = files(providers.provider { unitTests.get().classpath })
    dependsOn("compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac")
    include(perfTestPattern)
    systemProperty("nightjar.perf.reportDir", layout.buildDirectory.dir("reports/perf").get().asFile.absolutePath)
    providers.gradleProperty("nightjar.perf.warmups").orNull?.let { systemProperty("nightjar.perf.warmups", it) }
    providers.gradleProperty("nightjar.perf.iterations").orNull?.let { systemProperty("nightjar.perf.iterations", it) }
    maxHeapSize = "2g"
    // A benchmark measures the machine it runs on now, so an earlier result is never reused.
    outputs.upToDateWhen { false }
}

dependencies {
    implementation(project(":contract"))
    implementation(project(":core:api"))
    implementation(project(":core:api:ui"))
    implementation(project(":dal:api"))
    implementation(project(":core:context"))
    implementation(project(":core:detection"))
    implementation(project(":core:baseline"))
    implementation(project(":core:correlation"))
    implementation(project(":core:policy"))
    implementation(project(":core:enforcement"))
    implementation(project(":core:alerts"))
    implementation(project(":core:recorder"))
    implementation(project(":core:store"))
    implementation(project(":dal:registry"))
    implementation(project(":backend:qualcomm"))
    implementation(project(":backend:aosp"))
    implementation(project(":backend:iradio3"))
    implementation(project(":backend:bridgeclient"))
    implementation(project(":backend:samsung"))
    implementation(project(":backend:mediatek"))
    implementation(project(":bridge"))
    implementation(project(":oem:oplus"))
    implementation(project(":hook"))
    implementation(project(":net:downloader"))
    implementation(project(":profiles"))
    implementation(project(":ui:design"))
    implementation(project(":ui:surface"))
    implementation(project(":ui:feature-onboarding"))
    implementation(project(":ui:feature-status"))
    implementation(project(":ui:feature-timeline"))
    implementation(project(":ui:feature-map"))
    implementation(project(":ui:feature-protect"))
    implementation(project(":ui:feature-incident"))
    implementation(project(":ui:feature-health"))
    implementation(project(":ui:feature-settings"))
    implementation(project(":ui:feature-research"))
    // The Hilt-free detection and correlation assembly, shared with the replay.
    implementation(project(":replay"))
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)
    // The developer export reads the recorder tables through the store database's open helper.
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.sqlite)
    // The shared screenshot harness (NjScreenshotRule) of the design module.
    testImplementation(testFixtures(project(":ui:design")))
    // The store fakes (in-memory analyzer state rows) for the checkpoint store tests.
    testImplementation(testFixtures(project(":core:store")))
    testImplementation(libs.androidx.navigation.testing)
    // kotlin.test needs its JUnit 4 variant on this classpath, or kotlin.test.Test does not resolve.
    testImplementation(libs.kotlin.test.junit)
    // The deep-link entry and router tests run on a device: the entry alias and the intents.
    androidTestImplementation(libs.bundles.android.instrumented.test)
    debugImplementation(project(":quality"))
}
