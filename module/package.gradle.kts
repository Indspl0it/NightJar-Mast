// Packaging of the boot module zip. build.gradle.kts applies this file.
//
//   ./gradlew :module:zip          (debug: the debug bridge)
//   ./gradlew :module:zipRelease   (release: the release bridge)
//
// Each task stages the module files, the bridge binary for each ABI and a SHA256SUMS file, then
// writes build/module/out/nightjar-mast-module.zip and nightjar-mast-module.zip.sha256 (debug), or the same
// two files under build/module/release/out (release). The app build copies
// the zip of its build type into its assets, with the sha256 file next to it.
//
// Properties (gradle.properties or -P):
//   nightjar.versionName       Module version. Default: 0.5.0. Keep it equal to the app version.
//   nightjar.versionCode       Module version code. Default: 1.
//   nightjar.module.bridgeDir  A folder with <abi>/libnjbridge.so. Default: the bridge build output of the
//                              build type, which makes the zip depend on the bridge build task.

import java.security.MessageDigest

/** Stages the module tree: scripts with LF line ends, module.prop, binaries and SHA256SUMS. */
abstract class StageBootModule : DefaultTask() {
    @get:Internal
    abstract val moduleDir: DirectoryProperty

    /** The module sources. The build folder is left out, because the zip tasks write there. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val moduleSources: FileTree
        get() = moduleDir.asFileTree.matching { exclude("build/**") }

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val bridgeDir: DirectoryProperty

    @get:Input
    abstract val versionName: Property<String>

    @get:Input
    abstract val versionCode: Property<String>

    @get:OutputDirectory
    abstract val stageDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val source = moduleDir.get().asFile
        val out = stageDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        require(versionCode.get().all { it.isDigit() }) { "nightjar.versionCode must be a number." }
        val prop = text(File(source, "module.prop.in"))
            .replace("@VERSION_NAME@", versionName.get())
            .replace("@VERSION_CODE@", versionCode.get())
        check(!prop.contains('@')) { "module.prop.in has a placeholder that was not filled." }
        File(out, "module.prop").writeText(prop)

        // The standard installer entry. Magisk runs it, and it hands over to customize.sh.
        val meta = File(out, "META-INF/com/google/android").apply { mkdirs() }
        File(meta, "update-binary").writeText(UPDATE_BINARY)
        File(meta, "updater-script").writeText("#MAGISK\n")

        for (name in REQUIRED_SCRIPTS + OPTIONAL_SCRIPTS) {
            val file = File(source, name)
            if (file.isFile) {
                File(out, name).writeText(text(file))
            } else if (name in REQUIRED_SCRIPTS) {
                throw GradleException("The boot module needs $name.")
            }
        }
        File(source, "lib").listFiles { f -> f.isFile && f.name.endsWith(".sh") }?.sortedBy { it.name }?.forEach {
            File(out, "lib").mkdirs()
            File(out, "lib/${it.name}").writeText(text(it))
        }
        // The SELinux rule templates. customize.sh turns them into sepolicy.rule at install.
        File(source, "sepolicy").listFiles { f -> f.isFile && f.name.endsWith(".rule.in") }?.sortedBy { it.name }?.forEach {
            File(out, "sepolicy").mkdirs()
            File(out, "sepolicy/${it.name}").writeText(text(it))
        }

        // The system tree that the root manager mounts over /system, for example the priv-app
        // permission allowlist. Text files get LF line ends; other files are copied as they are.
        // Files are visited in path order, so the stage, and with it the zip, is reproducible.
        val system = File(source, SYSTEM_DIR)
        if (system.isDirectory) {
            system.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(source).invariantSeparatorsPath }
                .forEach { file ->
                    val rel = file.relativeTo(source).invariantSeparatorsPath
                    val target = File(out, rel)
                    target.parentFile.mkdirs()
                    if (file.extension.lowercase() in TEXT_EXTENSIONS) {
                        target.writeText(text(file))
                    } else {
                        file.copyTo(target, overwrite = true)
                    }
                }
        }

        var abis = 0
        for (abi in ABIS) {
            val binary = File(bridgeDir.get().asFile, "$abi/$BRIDGE_LIBRARY")
            if (!binary.isFile) continue
            val target = File(out, "bin/$abi/$BRIDGE_NAME")
            target.parentFile.mkdirs()
            binary.copyTo(target, overwrite = true)
            abis++
        }
        if (abis == 0) throw GradleException("No bridge binary found in ${bridgeDir.get().asFile}.")

        // The content id: one hash over every staged file except module.prop. The app compares it
        // with the id of the installed module, so a module whose scripts or bridge changed is
        // updated also when the version code stayed the same.
        val contentId = out.walkTopDown()
            .filter { it.isFile && it.name != "module.prop" }
            .map { it.relativeTo(out).invariantSeparatorsPath }
            .sorted()
            .joinToString("") { "${sha256(File(out, it))}  $it\n" }
            .let { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()) }
            .joinToString("") { "%02x".format(it) }
        val propFile = File(out, "module.prop")
        val propText = propFile.readText()
        propFile.writeText((if (propText.endsWith("\n")) propText else propText + "\n") + "contentId=$contentId\n")

        val sums = out.walkTopDown()
            .filter { it.isFile && it.name != SUMS_FILE }
            .map { it.relativeTo(out).invariantSeparatorsPath }
            .sorted()
            .joinToString("") { "${sha256(File(out, it))}  $it\n" }
        File(out, SUMS_FILE).writeText(sums)
    }

    /** The file text with LF line ends. Scripts with CR characters fail in the device shell. */
    private fun text(file: File): String = file.readText().replace("\r\n", "\n").replace("\r", "\n")

    companion object {
        val REQUIRED_SCRIPTS = listOf("customize.sh", "service.sh", "post-fs-data.sh")
        val OPTIONAL_SCRIPTS = listOf("action.sh", "uninstall.sh")
        val ABIS = listOf("arm64-v8a", "x86_64")
        const val BRIDGE_LIBRARY = "libnjbridge.so"
        const val BRIDGE_NAME = "nightjar-mast-bridge"
        const val SUMS_FILE = "SHA256SUMS"
        const val SYSTEM_DIR = "system"
        val TEXT_EXTENSIONS = setOf("xml", "conf", "prop", "txt", "sh", "rc")

        /** The module installer entry of the Magisk module template (Magisk 20.4 and later). */
        val UPDATE_BINARY = """
            |#!/sbin/sh
            |umask 022
            |ui_print() { echo "${'$'}1"; }
            |require_new_magisk() {
            |  ui_print "! NightJar needs Magisk 20.4 or later, KernelSU or APatch."
            |  exit 1
            |}
            |OUTFD=${'$'}2
            |ZIPFILE=${'$'}3
            |mount /data 2>/dev/null
            |[ -f /data/adb/magisk/util_functions.sh ] || require_new_magisk
            |. /data/adb/magisk/util_functions.sh
            |[ "${'$'}MAGISK_VER_CODE" -lt 20400 ] && require_new_magisk
            |install_module
            |exit 0
            |""".trimMargin()

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/** Writes the sha256 of the module zip next to it. */
abstract class BootModuleChecksum : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val zipFile: RegularFileProperty

    @get:OutputFile
    abstract val checksumFile: RegularFileProperty

    @TaskAction
    fun write() {
        checksumFile.get().asFile.writeText(StageBootModule.sha256(zipFile.get().asFile) + "\n")
    }
}

val bridgeDirOverride = providers.gradleProperty("nightjar.module.bridgeDir")

/**
 * Registers the stage, zip and checksum tasks of one build type. The bridge in the module must be built
 * with the same data key as the bridge in the app of that build type: the debug bridge for debug, the
 * release bridge (the release data key, reproducible) for release. A release APK or a release asset with
 * the debug bridge would pin a debug key that exists in one checkout only.
 *
 * @param suffix "" for debug, "Release" for release: the end of the task names.
 * @param folder the folder under build/module: "" for debug, "release/" for release.
 * @param bridgeTask the bridge task that builds the binaries of this build type.
 * @param bridgeJniLibs the folder of those binaries, under the root project.
 */
fun registerBootModuleTasks(suffix: String, folder: String, bridgeTask: String, bridgeJniLibs: String) {
    val stage = tasks.register("stageBootModule$suffix", StageBootModule::class.java) {
        moduleDir.set(layout.projectDirectory)
        if (bridgeDirOverride.isPresent) {
            bridgeDir.set(rootProject.layout.projectDirectory.dir(bridgeDirOverride.get()))
        } else {
            bridgeDir.set(rootProject.layout.projectDirectory.dir(bridgeJniLibs))
            dependsOn(bridgeTask)
        }
        versionName.set(providers.gradleProperty("nightjar.versionName").orElse("0.5.0"))
        versionCode.set(providers.gradleProperty("nightjar.versionCode").orElse("1"))
        stageDir.set(layout.buildDirectory.dir("module/${folder}stage"))
    }

    val zip = tasks.register("moduleZip$suffix", Zip::class.java) {
        from(stage.flatMap { it.stageDir })
        archiveFileName.set("nightjar-mast-module.zip")
        destinationDirectory.set(layout.buildDirectory.dir("module/${folder}out"))
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        filePermissions { unix("0644") }
        dirPermissions { unix("0755") }
    }

    tasks.register("zip$suffix", BootModuleChecksum::class.java) {
        description = "Builds the " + (if (suffix.isEmpty()) "debug" else "release") + " boot module zip and its sha256."
        group = "build"
        zipFile.set(zip.flatMap { it.archiveFile })
        checksumFile.set(layout.buildDirectory.file("module/${folder}out/nightjar-mast-module.zip.sha256"))
    }
}

registerBootModuleTasks("", "", ":bridge:buildBridgeBinaries", "bridge/build/bridge/jniLibs")
registerBootModuleTasks("Release", "release/", ":bridge:buildBridgeBinariesRelease", "bridge/build/bridge/release/jniLibs")
