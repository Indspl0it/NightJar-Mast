package dev.nightjar.mast.bridge.module

import java.io.File

/**
 * The bridge requests of a module install or remove.
 *
 * The bridge checks the staged zip against [install]'s `sha256`, which the authenticated app
 * sends, and checks that the zip's `nightjar-mast-bridge` entry equals its own binary hash. Only then
 * does it run the fixed provider command (`magisk --install-module`, `ksud module install` or
 * `apd module install`). [remove] runs the fixed provider remove command.
 */
public interface ModuleBridge {
    /** Asks the bridge to verify and install the zip in the staging folder. Blocks until it answers. */
    public fun install(sha256: String): BridgeModuleResult

    /** Asks the bridge to mark the module for removal. Blocks until it answers. */
    public fun remove(): BridgeModuleResult
}

/** The root file steps of a module install. */
public interface ModuleFiles {
    /**
     * Copies [zip] to the bridge staging folder as root, checks that the copy has [sha256] and makes
     * it readable by root only. Returns null on success, otherwise a fixed reason. A failed copy
     * leaves no staged file.
     */
    public fun stage(zip: File, sha256: String): String?

    /** Removes the staged zip. Returns false when the removal failed. */
    public fun clearStaging(): Boolean

    /** Reads the provider folders, or null when root or the folders cannot be read. */
    public fun readFolders(): ModuleFolders?
}
