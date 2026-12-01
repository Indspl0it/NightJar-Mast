package dev.nightjar.mast.quality.static.bridgeexec

import java.io.File

/** Finds the bridge directory of the repository and lists its Rust sources. */
internal object BridgeTree {

    /**
     * The `bridge/` directory. The search starts at the test working directory and goes up until a
     * directory holds both `settings.gradle.kts` and `bridge/Cargo.toml`.
     */
    fun bridgeDir(start: File = File(System.getProperty("user.dir")).absoluteFile): File {
        var dir: File? = start
        while (dir != null) {
            val bridge = File(dir, "bridge")
            if (File(dir, "settings.gradle.kts").isFile && File(bridge, "Cargo.toml").isFile) return bridge
            dir = dir.parentFile
        }
        error("No repository root with bridge/Cargo.toml above $start")
    }

    /**
     * Every `.rs` file under [bridge], as paths relative to it with `/` separators. Build output
     * (`target` directories) and hidden directories are skipped. Symbolic links are not followed,
     * so a link loop cannot hang the walk.
     */
    fun rustFiles(bridge: File): List<String> = bridge.walkTopDown()
        .onEnter { dir -> dir == bridge || (dir.name != "target" && !dir.name.startsWith(".") && !isLink(dir)) }
        .filter { it.isFile && it.name.endsWith(".rs") }
        .map { it.relativeTo(bridge).invariantSeparatorsPath }
        .sorted()
        .toList()

    /** Manifests of the workspace member crates (`crates/<name>/Cargo.toml`). */
    fun memberManifests(bridge: File): List<String> =
        File(bridge, "crates").listFiles().orEmpty()
            .filter { it.isDirectory && File(it, "Cargo.toml").isFile }
            .map { "crates/${it.name}/Cargo.toml" }
            .sorted()

    private fun isLink(file: File): Boolean = java.nio.file.Files.isSymbolicLink(file.toPath())
}
