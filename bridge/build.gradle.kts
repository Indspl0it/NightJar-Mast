// Kotlin launcher and packaging of the root bridge binaries. The Rust workspace shares this folder.
//
// The task buildBridgeBinaries runs cargo in this folder for each Android ABI and puts the two
// binaries into the jniLibs of every variant:
//
//   lib/<abi>/libnjbridge.so   from the crate nj-bridge (binary nightjar-mast-bridge)
//   lib/<abi>/libnjprobe.so    from the crate nj-probe (binary nightjar-mast-probe)
//
// The "lib" prefix and ".so" suffix make the package manager extract the files into
// nativeLibraryDir, from where the launcher starts them. The app module packages native
// libraries extracted (useLegacyPackaging = true) and keeps their symbols (keepDebugSymbols), so
// that the installed files stay executable and keep the sha256 in BuildConfig. Packaging options
// of a library apply only to its own test APK, so the app build file sets the same two options
// for the app APK.
//
// BuildConfig gets one sha256 constant per binary and ABI, for example BRIDGE_SHA256_ARM64_V8A
// and PROBE_SHA256_ARM64_V8A. The launcher compares them with the files on the device. An empty
// constant means that the binary was not built (nightjar.bridge.skipNative): the launcher must
// then refuse to start the binary.
//
// The build inputs include the NDK revision (Pkg.Revision in <ndk>/source.properties) and the
// "rustc -V" text, so a new toolchain rebuilds the binaries.
//
// Settings (Gradle properties, for example in ~/.gradle/gradle.properties or with -P):
//
//   nightjar.bridge.abis        Comma list of ABIs. Default: arm64-v8a. Allowed: arm64-v8a, x86_64.
//   nightjar.ndk.dir            The Android NDK folder. Else ANDROID_NDK_HOME, ANDROID_NDK_ROOT,
//                               or the single NDK installed under <sdk>/ndk.
//   nightjar.cargo              The cargo executable. Default: cargo on PATH.
//   nightjar.bridge.certSha256  The SHA-256 of the app signing certificate that the bridge pins
//                               (NJ_CERT_SHA256). Default: the release certificate. A debug APK is
//                               signed with the debug key, so a debug build on a phone sets this to
//                               the debug certificate digest, or the bridge refuses the app.
//   nightjar.bridge.skipNative  true builds debug variants without the binaries, with a warning.
//                               A release variant then fails. Use it only where no NDK exists.
//
// Data signing key (NJ_DATA_SPKI): the bridge accepts a device profile only with a signature of
// the data signing key that it has compiled in. Each build type gets its own binaries, so that
// key matches the key that signs the profiles of that build type (build-logic DataSigning):
//
//   debug     buildBridgeBinaries: the debug key of this checkout (build/nightjar/data-signing-
//             debug.key at the root, created here when it is missing). No setting is needed.
//   release   buildBridgeBinariesRelease: the key in the environment variable NJ_DATA_SIGNING_KEY,
//             or the release key that the bridge has compiled in when the variable is not set.
//
// The boot module zip packages the debug binaries.
//
// The build never downloads anything: cargo runs with --locked --offline. Fetch the crates once
// with "cargo fetch --locked" in this folder. Output is reproducible: paths of the checkout, the
// cargo home and the target folder are remapped, and the build id is a hash of the content.

import com.android.build.api.variant.BuildConfigField
import dev.nightjar.mast.buildlogic.datasign.DataSigningKeys
import java.security.MessageDigest
import java.util.Properties
import javax.inject.Inject

plugins {
    alias(libs.plugins.nightjar.android.library)
}

/** The Android ABIs that the bridge supports, with their Rust target. */
val bridgeAbiTargets: Map<String, String> = mapOf(
    "arm64-v8a" to "aarch64-linux-android",
    "x86_64" to "x86_64-linux-android",
)

val requestedBridgeAbis: List<String> = providers.gradleProperty("nightjar.bridge.abis")
    .orElse("arm64-v8a")
    .get()
    .split(',')
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .distinct()

if (requestedBridgeAbis.isEmpty()) {
    throw GradleException("nightjar.bridge.abis is empty. Set it to arm64-v8a, x86_64 or both.")
}
requestedBridgeAbis.firstOrNull { it !in bridgeAbiTargets }?.let { bad ->
    throw GradleException(
        "nightjar.bridge.abis has the unsupported ABI '$bad'. Supported: ${bridgeAbiTargets.keys.joinToString()}.",
    )
}

val skipBridgeNative: Boolean = providers.gradleProperty("nightjar.bridge.skipNative")
    .map { it.trim().equals("true", ignoreCase = true) }
    .orElse(false)
    .get()

android {
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }
    packaging {
        jniLibs {
            // This block covers only the test APK of this library. The app build file sets the same
            // options for the app APK. The binaries are executables, not libraries: stripping would
            // change their sha256.
            keepDebugSymbols += setOf("**/${BuildBridgeBinaries.BRIDGE_FILE}", "**/${BuildBridgeBinaries.PROBE_FILE}")
            useLegacyPackaging = true
        }
    }
}

/**
 * Builds nightjar-mast-bridge and nightjar-mast-probe with cargo for each ABI and copies them into a
 * jniLibs folder (`<abi>/libnjbridge.so`, `<abi>/libnjprobe.so`). Writes the sha256 of every
 * file into [checksumFile]. Every problem (no NDK, no cargo, a failed or empty build) fails the
 * task with one clear message. It never packages nothing in silence.
 */
abstract class BuildBridgeBinaries @Inject constructor(
    private val exec: ExecOperations,
) : DefaultTask() {

    /** Every file that changes the binaries: crate sources, manifests, lock file, toolchain. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** The ABIs to build, in order. */
    @get:Input
    abstract val abis: ListProperty<String>

    /** The Rust target of each ABI. */
    @get:Input
    abstract val abiTargets: MapProperty<String, String>

    /** The Android API level of the NDK linker. */
    @get:Input
    abstract val apiLevel: Property<Int>

    /** Pkg.Revision of the NDK that the build finds, or "none". A new NDK rebuilds the binaries. */
    @get:Input
    abstract val ndkRevision: Property<String>

    /** The "rustc -V" text, or "unavailable". A new Rust toolchain rebuilds the binaries. */
    @get:Input
    abstract val rustcVersion: Property<String>

    /** The cargo workspace folder. */
    @get:Internal
    abstract val workspaceDir: DirectoryProperty

    /** The cargo target folder. */
    @get:Internal
    abstract val cargoTargetDir: DirectoryProperty

    /** The cargo executable. */
    @get:Input
    abstract val cargo: Property<String>

    /** The pinned app certificate digest for NJ_CERT_SHA256, or empty for the release pin. */
    @get:Input
    abstract val certSha256: Property<String>

    /** The data signing public key for NJ_DATA_SPKI (base64 SubjectPublicKeyInfo), or empty for the release key. */
    @get:Input
    abstract val dataSpki: Property<String>

    /** The NDK folder from the Gradle property, if set. */
    @get:Internal
    abstract val ndkFromProperty: Property<String>

    /** The NDK folder from ANDROID_NDK_HOME, if set. */
    @get:Internal
    abstract val ndkFromHome: Property<String>

    /** The NDK folder from ANDROID_NDK_ROOT, if set. */
    @get:Internal
    abstract val ndkFromRoot: Property<String>

    /** The Android SDK folder, if known. */
    @get:Internal
    abstract val sdkDir: Property<String>

    /** The cargo home, for path remapping. */
    @get:Internal
    abstract val cargoHome: Property<String>

    /** The jniLibs folder that the variants package. */
    @get:OutputDirectory
    abstract val jniLibsDir: DirectoryProperty

    /** `KEY=sha256` lines, for example `BRIDGE_SHA256_ARM64_V8A=...`. */
    @get:OutputFile
    abstract val checksumFile: RegularFileProperty

    /**
     * The only NDK revision (Pkg.Revision) that this build accepts, or empty for any NDK. The release
     * build sets it, because the NDK is an input of the binaries: another revision builds other bytes.
     */
    @get:Input
    abstract val requiredNdkRevision: Property<String>

    @TaskAction
    fun build() {
        val ndk = resolveNdk()
        val required = requiredNdkRevision.getOrElse("").trim()
        if (required.isNotEmpty()) {
            val found = ndkRevision(ndk)
            if (found != required) {
                throw GradleException(
                    "The release bridge must be built with the Android NDK $required, but $ndk is NDK $found. " +
                        "Install it with the SDK manager (ndk;$required) and set ANDROID_NDK_HOME or nightjar.ndk.dir to it.",
                )
            }
        }
        val bin = prebuiltBin(ndk)
        val workspace = workspaceDir.get().asFile
        val targetDir = cargoTargetDir.get().asFile
        val out = jniLibsDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        // A failed run must not leave checksums of an older build behind.
        checksumFile.get().asFile.delete()
        val checksums = sortedMapOf<String, String>()
        val selected = abis.get()
        if (selected.isEmpty()) throw GradleException("No ABI is selected for the bridge binaries.")

        for (abi in selected) {
            val triple = abiTargets.get()[abi]
                ?: throw GradleException("The ABI '$abi' has no Rust target.")
            val linker = toolFile(bin, "$triple${apiLevel.get()}-clang", script = true)
            val archiver = toolFile(bin, "llvm-ar", script = false)
            runCargo(workspace, targetDir, triple, linker, archiver, ndk)

            val releaseDir = File(targetDir, "$triple/release")
            val abiDir = File(out, abi).apply { mkdirs() }
            for ((crateBinary, fileName, prefix) in BINARIES) {
                // Android binaries have no file suffix.
                val built = File(releaseDir, crateBinary)
                if (!built.isFile || built.length() == 0L) {
                    throw GradleException(
                        "cargo finished but $crateBinary for $abi is missing or empty at $built. " +
                            "Nothing was packaged.",
                    )
                }
                val packaged = File(abiDir, fileName)
                built.copyTo(packaged, overwrite = true)
                checksums["${prefix}_SHA256_${abiKey(abi)}"] = sha256(packaged)
            }
        }

        val text = checksums.entries.joinToString(separator = "\n", postfix = "\n") { "${it.key}=${it.value}" }
        checksumFile.get().asFile.apply { parentFile.mkdirs() }.writeText(text)
        logger.lifecycle("Bridge binaries packaged for ${selected.joinToString()}.")
    }

    /** Finds the NDK, or fails with the ways to set it. */
    private fun resolveNdk(): File {
        val found = findNdk(ndkFromProperty.orNull, ndkFromHome.orNull, ndkFromRoot.orNull, sdkDir.orNull)
        return found.dir ?: throw GradleException(found.problem)
    }

    /** The NDK clang and llvm tool folder for this host. */
    private fun prebuiltBin(ndk: File): File {
        val hosts = File(ndk, "toolchains/llvm/prebuilt").listFiles()
            ?.filter { File(it, "bin").isDirectory }
            ?.sortedBy { it.name }
            .orEmpty()
        val host = hosts.firstOrNull { it.name.startsWith(hostTag()) } ?: hosts.singleOrNull()
            ?: throw GradleException("The NDK at $ndk has no prebuilt LLVM toolchain for this computer.")
        return File(host, "bin")
    }

    private fun hostTag(): String {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            os.startsWith("windows") -> "windows"
            os.startsWith("mac") -> "darwin"
            else -> "linux"
        }
    }

    private fun isWindows(): Boolean = hostTag() == "windows"

    /** A tool in the NDK bin folder. On Windows, clang wrappers end in .cmd and tools in .exe. */
    private fun toolFile(bin: File, name: String, script: Boolean): File {
        val suffix = when {
            !isWindows() -> ""
            script -> ".cmd"
            else -> ".exe"
        }
        val file = File(bin, name + suffix)
        if (!file.isFile) {
            throw GradleException(
                "The NDK tool $name was not found at $file. Use an NDK that supports API ${apiLevel.get()}.",
            )
        }
        return file
    }

    private fun runCargo(workspace: File, targetDir: File, triple: String, linker: File, archiver: File, ndk: File) {
        val envTriple = triple.uppercase().replace('-', '_')
        val ccTriple = triple.replace('-', '_')
        // Remaps make the binaries independent of where the checkout, the cargo home and the
        // target folder are. rustc applies the last matching remap, so the target folder (which
        // can sit below the checkout) comes last.
        val remaps = buildList {
            add("--remap-path-prefix=${workspace.absolutePath}=/nightjar/bridge")
            cargoHome.orNull?.takeIf { it.isNotBlank() }?.let { add("--remap-path-prefix=$it=/cargo") }
            add("--remap-path-prefix=${targetDir.absolutePath}=/nightjar/target")
        }
        val rustflags = (remaps + "-Clink-arg=-Wl,--build-id=sha1").joinToString(separator = "\u001f")

        val result = try {
            exec.exec {
                val spec = this
                spec.workingDir = workspace
                spec.isIgnoreExitValue = true
                spec.executable = cargo.get()
                spec.args(
                    "build", "--release", "--locked", "--offline",
                    "--target", triple,
                    "--package", "nj-bridge", "--package", "nj-probe",
                    "--target-dir", targetDir.absolutePath,
                )
                spec.environment("CARGO_TARGET_${envTriple}_LINKER", linker.absolutePath)
                spec.environment("CARGO_TARGET_${envTriple}_AR", archiver.absolutePath)
                spec.environment("CC_$ccTriple", linker.absolutePath)
                spec.environment("AR_$ccTriple", archiver.absolutePath)
                spec.environment("CARGO_ENCODED_RUSTFLAGS", rustflags)
                spec.environment("ANDROID_NDK_HOME", ndk.absolutePath)
                spec.environment("CARGO_NET_OFFLINE", "true")
                spec.environment("CARGO_TERM_COLOR", "never")
                certSha256.get().trim().takeIf { it.isNotEmpty() }?.let { spec.environment("NJ_CERT_SHA256", it) }
                dataSpki.get().trim().takeIf { it.isNotEmpty() }?.let { spec.environment("NJ_DATA_SPKI", it) }
            }
        } catch (e: Exception) {
            throw GradleException(
                "cargo could not start ('${cargo.get()}'). Install Rust with rustup, or set nightjar.cargo " +
                    "to the cargo executable.",
                e,
            )
        }
        if (result.exitValue != 0) {
            throw GradleException(
                "cargo build for $triple failed with exit code ${result.exitValue}. Nothing was packaged. " +
                    "If it reports missing crates, run \"cargo fetch --locked\" in ${workspace.absolutePath} once.",
            )
        }
    }

    companion object {
        const val BRIDGE_FILE = "libnjbridge.so"
        const val PROBE_FILE = "libnjprobe.so"

        /** The NDK revision of the release bridge. Change it on purpose, together with .github/workflows. */
        const val RELEASE_NDK_REVISION = "30.0.16248370"

        /** Cargo binary name, packaged file name, BuildConfig prefix. */
        val BINARIES: List<Triple<String, String, String>> = listOf(
            Triple("nightjar-mast-bridge", BRIDGE_FILE, "BRIDGE"),
            Triple("nightjar-mast-probe", PROBE_FILE, "PROBE"),
        )

        /** The NDK folder, or the message that says why none was found. */
        class NdkSearch(val dir: File?, val problem: String)

        /**
         * Finds the NDK: the first of [fromProperty], [fromHome] and [fromRoot] that is set, else the
         * single NDK under `<sdk>/ndk`. A set source that is not an NDK is a problem, never skipped.
         * Never throws, so that the input provider and the task share one search.
         */
        fun findNdk(fromProperty: String?, fromHome: String?, fromRoot: String?, sdkDir: String?): NdkSearch {
            val candidates = listOfNotNull(
                fromProperty?.let { "nightjar.ndk.dir" to it },
                fromHome?.let { "ANDROID_NDK_HOME" to it },
                fromRoot?.let { "ANDROID_NDK_ROOT" to it },
            ).filter { it.second.isNotBlank() }
            candidates.firstOrNull()?.let { (source, path) ->
                val dir = File(path.trim())
                if (isNdk(dir)) return NdkSearch(dir, "")
                return NdkSearch(null, "$source points to '$path', which is not an Android NDK (no source.properties).")
            }
            val sdk = sdkDir?.takeIf { it.isNotBlank() }?.let(::File)
            val installed = sdk
                ?.let { File(it, "ndk").listFiles()?.filter(::isNdk)?.sortedBy { f -> f.name } }
                .orEmpty()
            return when {
                installed.size == 1 -> NdkSearch(installed.single(), "")
                installed.size > 1 -> NdkSearch(
                    null,
                    "More than one Android NDK is installed under ${File(sdk, "ndk")} " +
                        "(${installed.joinToString { it.name }}). Set nightjar.ndk.dir to the one to use.",
                )
                else -> NdkSearch(
                    null,
                    "The bridge binaries need the Android NDK, and none was found. Install it with the SDK " +
                        "manager, then set nightjar.ndk.dir or ANDROID_NDK_HOME. Without an NDK, only a debug " +
                        "build is possible, with -Pnightjar.bridge.skipNative=true, and it has no bridge.",
                )
            }
        }

        fun isNdk(dir: File): Boolean = File(dir, "source.properties").isFile

        /** Pkg.Revision from `<ndk>/source.properties`, or "unknown" when it cannot be read. */
        fun ndkRevision(ndk: File): String = try {
            val properties = Properties()
            File(ndk, "source.properties").inputStream().use { properties.load(it) }
            properties.getProperty("Pkg.Revision")?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown"
        } catch (e: java.io.IOException) {
            "unknown"
        }

        /** The rustc next to [cargo] when [cargo] is a path, else rustc on PATH. */
        fun rustcBeside(cargo: String): String {
            val cargoFile = File(cargo)
            if (cargoFile.parentFile == null) return "rustc"
            val suffix = if (cargoFile.name.endsWith(".exe", ignoreCase = true)) ".exe" else ""
            return File(cargoFile.parentFile, "rustc$suffix").path
        }

        /** The BuildConfig suffix of an ABI: arm64-v8a gives ARM64_V8A. */
        fun abiKey(abi: String): String = abi.uppercase().replace('-', '_')

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString(separator = "") { "%02x".format(it) }
        }

        /** Reads one checksum. A missing key fails, so BuildConfig never gets an empty value. */
        fun readChecksum(file: File, key: String): String {
            val properties = Properties()
            file.inputStream().use { properties.load(it) }
            val value = properties.getProperty(key)
            if (value == null || !value.matches(Regex("[0-9a-f]{64}"))) {
                throw GradleException("The bridge checksum $key is missing from $file.")
            }
            return value
        }
    }
}

/**
 * Stands in for [BuildBridgeBinaries] when nightjar.bridge.skipNative is true. For a variant with
 * the debug build type it gives an empty jniLibs folder and warns. For any other variant
 * ([release] true) it fails, so a release never ships without the bridge.
 */
abstract class RefuseSkippedBridge : DefaultTask() {
    @get:Input
    abstract val release: Property<Boolean>

    @get:OutputDirectory
    abstract val jniLibsDir: DirectoryProperty

    @TaskAction
    fun check() {
        if (release.get()) {
            throw GradleException(
                "nightjar.bridge.skipNative is true, but a release build must contain the bridge binaries. " +
                    "Install the Android NDK and build without that property.",
            )
        }
        jniLibsDir.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        logger.warn(
            "WARNING: the bridge binaries are not built (nightjar.bridge.skipNative=true). This build has no bridge.",
        )
    }
}

val bridgeWorkspace: Directory = layout.projectDirectory

/**
 * Registers the cargo build of one build type. [dir] is empty for debug, which keeps the folders
 * that the boot module zip reads.
 */
fun registerBridgeBinaries(name: String, buildType: String, dir: String, spki: Provider<String>, requiredNdk: String = "") =
    tasks.register(name, BuildBridgeBinaries::class.java) {
        val task = this
        task.group = "nightjar"
        task.description = "Builds the $buildType bridge and probe binaries with cargo and puts them into jniLibs."
        task.dataSpki.set(spki)
        task.requiredNdkRevision.set(requiredNdk)
        task.sources.from(
            bridgeWorkspace.files("Cargo.toml", "Cargo.lock", "rust-toolchain.toml", "clippy.toml"),
            bridgeWorkspace.dir(".cargo"),
            bridgeWorkspace.dir("crates").asFileTree.matching {
                val filter = this
                filter.exclude("*/fuzz/**", "**/target/**")
            },
            // nj-proto generates its code from the contract schema.
            file("../contract/src/main/proto"),
        )
        task.abis.set(requestedBridgeAbis)
        task.abiTargets.set(bridgeAbiTargets)
        // The NDK linker level is the app's minimum SDK level (the same level as .cargo/config.toml).
        task.apiLevel.set(libs.versions.androidMinSdk.map { it.trim().toInt() })
        task.workspaceDir.set(bridgeWorkspace)
        task.cargoTargetDir.set(layout.buildDirectory.dir("cargo$dir"))
        val cargoExe = providers.gradleProperty("nightjar.cargo").orElse("cargo")
        val ndkProperty = providers.gradleProperty("nightjar.ndk.dir")
        val ndkHome = providers.environmentVariable("ANDROID_NDK_HOME")
        val ndkRoot = providers.environmentVariable("ANDROID_NDK_ROOT")
        val sdkPath = androidComponents.sdkComponents.sdkDirectory.map { it.asFile.absolutePath }
        task.cargo.set(cargoExe)
        task.certSha256.set(providers.gradleProperty("nightjar.bridge.certSha256").orElse(""))
        task.ndkFromProperty.set(ndkProperty)
        task.ndkFromHome.set(ndkHome)
        task.ndkFromRoot.set(ndkRoot)
        task.sdkDir.set(sdkPath)
        // The same search as the task action. No NDK gives "none", and the action then fails clearly.
        task.ndkRevision.set(
            providers.provider {
                BuildBridgeBinaries.findNdk(ndkProperty.orNull, ndkHome.orNull, ndkRoot.orNull, sdkPath.orNull)
                    .dir?.let { BuildBridgeBinaries.ndkRevision(it) } ?: "none"
            },
        )
        // rustc runs in the workspace, so rust-toolchain.toml picks the same toolchain as cargo.
        val rustcText: Provider<String> = providers.exec {
            val spec = this
            spec.workingDir = bridgeWorkspace.asFile
            spec.executable = BuildBridgeBinaries.rustcBeside(cargoExe.get())
            spec.args("-V")
            spec.isIgnoreExitValue = true
        }.standardOutput.asText
        task.rustcVersion.set(
            providers.provider {
                try {
                    rustcText.get().trim().ifEmpty { "unavailable" }
                } catch (e: Exception) {
                    // No rustc: the input stays stable and the cargo run fails with its own message.
                    "unavailable"
                }
            },
        )
        task.cargoHome.set(
            providers.environmentVariable("CARGO_HOME")
                .orElse(providers.systemProperty("user.home").map { "$it/.cargo" }),
        )
        task.jniLibsDir.set(layout.buildDirectory.dir("bridge$dir/jniLibs"))
        task.checksumFile.set(layout.buildDirectory.file("bridge$dir/sha256.properties"))
    }

// Debug: the public key of the debug data key of this checkout. The key is created now when it
// is missing, and its content is a configuration input, so a new key builds a new bridge.
val debugDataKeyFile: RegularFile = rootProject.layout.buildDirectory.file(DataSigningKeys.DEBUG_KEY_PATH).get()
val debugDataSpki: Provider<String> = if (skipBridgeNative) {
    providers.provider { "" }
} else {
    DataSigningKeys.ensureDebugKey(debugDataKeyFile.asFile)
    providers.fileContents(debugDataKeyFile).asText.map { DataSigningKeys.publicKeyOf(it) }
}

// Release: the public key of NJ_DATA_SIGNING_KEY, or empty for the release key of the bridge.
val releaseDataSpki: Provider<String> = providers.environmentVariable(DataSigningKeys.ENV_KEY)
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .map { DataSigningKeys.publicKeyOf(it) }
    .orElse("")

val buildBridgeBinaries = registerBridgeBinaries("buildBridgeBinaries", "debug", "", debugDataSpki)
val buildBridgeBinariesRelease = registerBridgeBinaries(
    "buildBridgeBinariesRelease",
    "release",
    "/release",
    releaseDataSpki,
    BuildBridgeBinaries.RELEASE_NDK_REVISION,
)

androidComponents {
    onVariants { variant ->
        val variantName = variant.name.replaceFirstChar { it.uppercase() }
        if (skipBridgeNative) {
            // Only the debug build type may skip the binaries. A missing or unknown build type
            // counts as release, so it is refused.
            val refuse = tasks.register("refuseSkippedBridge$variantName", RefuseSkippedBridge::class.java) {
                val task = this
                task.release.set(variant.buildType != "debug")
                task.jniLibsDir.set(layout.buildDirectory.dir("bridge/skipped/${variant.name}"))
            }
            variant.sources.jniLibs?.addGeneratedSourceDirectory(refuse, RefuseSkippedBridge::jniLibsDir)
            for (abi in requestedBridgeAbis) {
                for ((_, _, prefix) in BuildBridgeBinaries.BINARIES) {
                    val key = "${prefix}_SHA256_${BuildBridgeBinaries.abiKey(abi)}"
                    variant.buildConfigFields?.put(
                        key,
                        BuildConfigField(
                            "String",
                            "\"\"",
                            "Empty: not built (nightjar.bridge.skipNative). The launcher refuses to start it.",
                        ),
                    )
                }
            }
        } else {
            // Each build type pins the data signing key that signs its profiles.
            val binaries = if (variant.buildType == "debug") buildBridgeBinaries else buildBridgeBinariesRelease
            variant.sources.jniLibs?.addGeneratedSourceDirectory(binaries, BuildBridgeBinaries::jniLibsDir)
            for (abi in requestedBridgeAbis) {
                for ((_, fileName, prefix) in BuildBridgeBinaries.BINARIES) {
                    val key = "${prefix}_SHA256_${BuildBridgeBinaries.abiKey(abi)}"
                    variant.buildConfigFields?.put(
                        key,
                        binaries.flatMap { it.checksumFile }.map { file ->
                            val hex = BuildBridgeBinaries.readChecksum(file.asFile, key)
                            BuildConfigField("String", "\"$hex\"", "sha256 of lib/$abi/$fileName")
                        },
                    )
                }
            }
        }
    }
}

// The boot module work adds its module zip packaging in its own file, without editing this one.
if (file("../module/package.gradle.kts").exists()) {
    apply(from = "../module/package.gradle.kts")
}
