package dev.nightjar.mast.app.wiring.module

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.bridge.module.BridgeModuleResult
import dev.nightjar.mast.bridge.module.ModuleBridge
import dev.nightjar.mast.bridge.module.RootModuleFiles
import dev.nightjar.mast.bridge.module.RootProviderKind
import dev.nightjar.mast.bridge.module.RootProviderProbe
import dev.nightjar.mast.bridge.module.ShellModuleBridge
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.SystemCommand
import nightjar.contract.v1.SystemCommandResult
import java.util.concurrent.atomic.AtomicLong

/**
 * [ModuleBridge] over the bridge system command, so the guarded writer runs a module install or
 * remove. Switch-off and Restore everything never remove the module.
 *
 * The staged zip is named by its bare file name. The app has already staged and hash-checked it
 * ([dev.nightjar.mast.bridge.module.ModuleFiles.stage]). The root manager is found by [provider]
 * and named in the request. Each call gets a new change number.
 *
 * The calls block until the bridge answers, as [ModuleBridge] says. The caller runs them on an IO
 * thread, so the blocking wait never holds the main thread.
 *
 * @param requests The bridge request channel, read at each call so a new connection is used.
 * @param provider Finds the root manager.
 * @param timeoutMs The longest wait for one answer.
 */
class SystemCommandModuleBridge(
    private val requests: () -> BridgeRequests,
    private val provider: RootProviderProbe,
    private val timeoutMs: Long = TIMEOUT_MS,
) : ModuleBridge {
    private val nextTxn = AtomicLong(System.currentTimeMillis())

    override fun install(sha256: String): BridgeModuleResult {
        if (!SHA256.matches(sha256)) return BridgeModuleResult.Refused(ShellModuleBridge.CODE_BAD_SHA)
        val kind = provider.detect() ?: return BridgeModuleResult.Refused(ShellModuleBridge.CODE_NO_MANAGER)
        return send(
            SystemCommand(
                txn_id = nextTxn.incrementAndGet(),
                module_install = SystemCommand.ModuleInstall(
                    provider = providerOf(kind),
                    staged_zip = STAGED_ZIP_NAME,
                ),
            ),
        )
    }

    override fun remove(): BridgeModuleResult {
        val kind = provider.detect() ?: return BridgeModuleResult.Refused(ShellModuleBridge.CODE_NO_MANAGER)
        return send(
            SystemCommand(
                txn_id = nextTxn.incrementAndGet(),
                module_remove = SystemCommand.ModuleRemove(provider = providerOf(kind)),
            ),
        )
    }

    private fun send(command: SystemCommand): BridgeModuleResult {
        val reply = runBlocking { requests().sendSystemCommand(command, timeoutMs) }
        return answerOf(reply)
    }

    companion object {
        /** The longest wait for the bridge answer of one module request. */
        const val TIMEOUT_MS: Long = 150_000L

        /** The bare file name of the staged zip in the bridge staging folder. */
        val STAGED_ZIP_NAME: String = RootModuleFiles.STAGED_ZIP.substringAfterLast('/')

        private val SHA256 = Regex("[0-9a-f]{64}")

        /** The longest provider output that is kept. */
        private const val MAX_OUTPUT_CHARS = 4_000

        fun providerOf(kind: RootProviderKind): SystemCommand.RootProvider = when (kind) {
            RootProviderKind.MAGISK -> SystemCommand.RootProvider.ROOT_PROVIDER_MAGISK
            RootProviderKind.KERNEL_SU -> SystemCommand.RootProvider.ROOT_PROVIDER_KERNEL_SU
            RootProviderKind.APATCH -> SystemCommand.RootProvider.ROOT_PROVIDER_APATCH
        }

        /** Maps the bridge answer to the module result. No answer gives [BridgeModuleResult.Unavailable]. */
        fun answerOf(reply: BridgeReply<SystemCommandResult>): BridgeModuleResult = when (reply) {
            is BridgeReply.NotSent, is BridgeReply.Unknown -> BridgeModuleResult.Unavailable
            is BridgeReply.Answered -> when (reply.value.status) {
                ExtStatus.EXT_STATUS_OK -> BridgeModuleResult.Done
                ExtStatus.EXT_STATUS_REFUSED, ExtStatus.EXT_STATUS_NOT_FOUND ->
                    BridgeModuleResult.Refused(reply.value.error_code.ifBlank { "refused" })
                ExtStatus.EXT_STATUS_UNSUPPORTED -> BridgeModuleResult.Unavailable
                else -> BridgeModuleResult.Failed(failureText(reply.value))
            }
        }

        private fun failureText(result: SystemCommandResult): String {
            val text = result.stdout.utf8().ifBlank { result.stderr.utf8() }.ifBlank { result.error_code }
            val shown = text.ifBlank { "failed" }
            return if (shown.length <= MAX_OUTPUT_CHARS) shown else shown.takeLast(MAX_OUTPUT_CHARS)
        }
    }
}
