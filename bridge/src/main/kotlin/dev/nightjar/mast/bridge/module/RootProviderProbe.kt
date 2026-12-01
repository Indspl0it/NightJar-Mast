package dev.nightjar.mast.bridge.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher

/** The root manager that installs modules on this phone. */
public enum class RootProviderKind { MAGISK, KERNEL_SU, APATCH }

/** Finds which root manager is present, so a module request names it. */
public fun interface RootProviderProbe {
    /** The root manager, or null when none is present or root cannot be used. Blocks. */
    public fun detect(): RootProviderKind?
}

/**
 * [RootProviderProbe] through the root shell. It runs one fixed read-only script: the same search
 * order as the install script (KernelSU, APatch, then Magisk), and prints the name that it found.
 */
public class ShellRootProviderProbe(private val shell: BridgeLauncher.RootShell) : RootProviderProbe {
    override fun detect(): RootProviderKind? {
        val result = shell.run(SCRIPT, TIMEOUT_MS)
        if (result.exitCode != 0) return null
        return when (result.stdout.trim().lineSequence().lastOrNull()?.trim()) {
            "ksud" -> RootProviderKind.KERNEL_SU
            "apd" -> RootProviderKind.APATCH
            "magisk" -> RootProviderKind.MAGISK
            else -> null
        }
    }

    internal companion object {
        const val TIMEOUT_MS: Long = 10_000L

        val SCRIPT: String = ShellModuleBridge.FIND_MANAGER + "echo \"${'$'}MGR\"\n"
    }
}
