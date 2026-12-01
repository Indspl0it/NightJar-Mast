package dev.nightjar.mast.app.wiring.bridge

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeSessionConfig
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeSessionConfigSource
import dev.nightjar.mast.core.api.security.SaltProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import nightjar.contract.v1.MaskSet
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/** Gives the log mask set of the current mode. */
fun interface BridgeMaskSetSource {
    /** The mask set: minimal, standard, research or custom. */
    fun current(): BridgeMaskSelection
}

/**
 * A mask set and, for [MaskSet.MASK_SET_CUSTOM], its log codes.
 *
 * @property maskSet the mask set.
 * @property customMask the log codes of a custom set. Empty for the other sets.
 */
class BridgeMaskSelection(val maskSet: MaskSet, val customMask: ByteArray = ByteArray(0)) {
    companion object {
        /**
         * The set that the app wants while no mode setting says otherwise: the standard set. It is
         * the set that the bridge profile selects, and the set that the OTA log mode check applies
         * after the connection. `Subscribe` therefore sends the set that is wanted anyway, so a
         * reconnect does not restart the bridge logger (a restart leaves a gap in the capture),
         * and the later apply of the same set changes nothing.
         */
        val DEFAULT: BridgeMaskSelection = BridgeMaskSelection(MaskSet.MASK_SET_STANDARD)
    }
}

/**
 * The app values that do not change while the process runs.
 *
 * @property appVersion the version name for `Hello`.
 * @property appUid the Linux UID of the app.
 * @property certPin SHA-256 of the app signing certificate, or null when it cannot be read.
 */
class AppIdentity(val appVersion: String, val appUid: Int, val certPin: ByteArray?)

/** Receives the reason when the session values are not ready. Never gets a secret. */
fun interface BridgeConfigLog {
    /** The values are not ready for [reason], a short machine-readable code. */
    fun notReady(reason: String)
}

/**
 * The session values of the bridge client, put together from their sources on each connection.
 *
 * It returns null, and the client does not connect and tries again later, while any part is not
 * ready: no signed profile matches this phone, no salt provider is bound or it fails, the signing
 * certificate cannot be read, or the bridge would refuse the values ([BridgeSessionConfig.problem]).
 * The salt is read on [ioDispatcher], because the first read can wait for the Keystore.
 *
 * @param profiles the signed profile of this phone.
 * @param salt the per-install identifier salt, or null when no provider is bound.
 * @param identity reads the app values.
 * @param maskSet the mask set of the current mode.
 * @param ioDispatcher the dispatcher for the salt and profile reads.
 * @param log receives each reason for a null result.
 */
class AppBridgeSessionConfigSource(
    private val profiles: SignedProfileSource,
    private val salt: SaltProvider?,
    private val identity: () -> AppIdentity,
    private val maskSet: BridgeMaskSetSource,
    private val ioDispatcher: CoroutineDispatcher,
    private val log: BridgeConfigLog,
) : BridgeSessionConfigSource {
    private val lastReason = AtomicReference<String?>(null)

    override suspend fun current(): BridgeSessionConfig? = withContext(ioDispatcher) {
        assemble()
    }

    private fun assemble(): BridgeSessionConfig? {
        val profile = profiles.current() ?: return notReady(REASON_NO_PROFILE)
        val saltProvider = salt ?: return notReady(REASON_NO_SALT)
        val saltBytes = try {
            saltProvider.salt()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return notReady(REASON_SALT_FAILED)
        }
        val app = try {
            identity()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return notReady(REASON_NO_CERT_PIN)
        }
        val pin = app.certPin ?: return notReady(REASON_NO_CERT_PIN)
        val mask = try {
            maskSet.current()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            BridgeMaskSelection.DEFAULT
        }
        val config = BridgeSessionConfig(
            appVersion = app.appVersion,
            identifierSalt = saltBytes,
            profileBytes = profile.bytes,
            profileSig = profile.signature,
            qdbSha256 = profile.mainQdbSha256,
            qdbs = profile.qdbs,
            appUid = app.appUid,
            certPin = pin,
            maskSet = mask.maskSet,
            customMask = mask.customMask,
        )
        val problem = config.problem()
        if (problem != null) return notReady(problem)
        lastReason.set(null)
        return config
    }

    /** Logs [reason] once per change, because the client asks again on each retry. */
    private fun notReady(reason: String): BridgeSessionConfig? {
        if (lastReason.getAndSet(reason) != reason) log.notReady(reason)
        return null
    }

    companion object {
        /** No signed profile matches this phone. */
        const val REASON_NO_PROFILE: String = "config_no_signed_profile"

        /** No salt provider is bound. */
        const val REASON_NO_SALT: String = "config_no_salt_provider"

        /** The salt provider failed. */
        const val REASON_SALT_FAILED: String = "config_salt_failed"

        /** The signing certificate could not be read. */
        const val REASON_NO_CERT_PIN: String = "config_no_cert_pin"
    }
}
