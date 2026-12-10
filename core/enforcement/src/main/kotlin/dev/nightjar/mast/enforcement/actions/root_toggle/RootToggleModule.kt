package dev.nightjar.mast.enforcement.actions.root_toggle

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.actions.block_2g.RootBinderEnable2gPort
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookFirstTogglePort
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookTogglePort
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.util.Optional
import javax.inject.Singleton

/** Tells whether the phone is on a trusted (saved) Wi-Fi network now. The app binds it. */
fun interface TrustedWifi {
    /** True on a trusted Wi-Fi network; false on another network, with no Wi-Fi, or when not known. */
    fun onTrustedWifi(): Boolean
}

/** The toggle actions that the root binder backs, with their configurations and capabilities. */
object RootToggleFeatures {
    /** The feature and action ID of "require encryption". */
    const val REQUIRE_ENCRYPTION_ID: String = "require_encryption"

    /** The feature and action ID of "VoLTE and Wi-Fi calling control". */
    const val VOLTE_VOWIFI_ID: String = "volte_vowifi_kill"

    /** Require encryption: `on` refuses null ciphering and null integrity. Device-wide. */
    val REQUIRE_ENCRYPTION: List<ToggleConfig> = listOf(
        ToggleConfig("on", mapOf(RootToggle.NULL_CIPHER_AND_INTEGRITY to false)),
    )

    /**
     * VoLTE and Wi-Fi calling, per SIM:
     * - `on`, or the preset mode `mode:vowifi_off_volte_off`: Wi-Fi calling and VoLTE off. The
     *   Lockdown preset selects that mode only when a voice fallback is proven.
     * - `mode:vowifi_off_volte_if_fallback`, or the preset mode `mode:vowifi_off`: Wi-Fi calling off.
     *   VoLTE stays as it is, because the action cannot confirm a fallback for voice calls, and
     *   VoLTE off without one stops normal calls.
     * - `mode:vowifi_known_only`, or the preset mode `mode:vowifi_trusted_only`: Wi-Fi calling off
     *   while the phone is not on a trusted Wi-Fi network ([notOnTrustedWifi] true), and back to the
     *   user's own value on a trusted network.
     */
    fun volteVowifi(notOnTrustedWifi: () -> Boolean): List<ToggleConfig> = listOf(
        ToggleConfig(
            "on",
            mapOf(RootToggle.IMS_WIFI_CALLING to false, RootToggle.IMS_VOLTE to false),
            aliases = setOf("mode:vowifi_off_volte_off"),
        ),
        ToggleConfig(
            "mode:vowifi_off_volte_if_fallback",
            mapOf(RootToggle.IMS_WIFI_CALLING to false),
            aliases = setOf("mode:vowifi_off"),
        ),
        ToggleConfig(
            "mode:vowifi_known_only",
            mapOf(RootToggle.IMS_WIFI_CALLING to false),
            aliases = setOf("mode:vowifi_trusted_only"),
            onlyWhen = notOnTrustedWifi,
        ),
    )

    /** The VoLTE and Wi-Fi calling configurations for encoding: the same order as [volteVowifi]. */
    val VOLTE_VOWIFI: List<ToggleConfig> = volteVowifi { true }

    /** The feature and action ID of "modem transparency events". */
    const val TRANSPARENCY_ID: String = "transparency_events"

    /**
     * Transparency events: `on` turns on the cellular identifier disclosure and the security
     * algorithm update indications. Device-wide. It only adds observation.
     */
    val TRANSPARENCY: List<ToggleConfig> = listOf(
        ToggleConfig(
            "on",
            mapOf(RootToggle.CELLULAR_IDENTIFIER_DISCLOSURE to true, RootToggle.SECURITY_ALGORITHMS_UPDATED to true),
        ),
    )

    /** The feature and action ID of "prefer 5G standalone (N1 mode)". */
    const val N1_MODE_ID: String = "sa_n1_mode"

    /**
     * N1 mode, per SIM: `on` enables N1 mode. It removes no network type. The action needs the SIM
     * concealment key observation as a capability; the policy turns the feature on only when it works.
     */
    val N1_MODE: List<ToggleConfig> = listOf(
        ToggleConfig("on", mapOf(RootToggle.N1_MODE to true)),
    )

    val CIPHER_REQUIRE: CapabilityId = CapabilityId("ctl.cipher.require")
    val IMS_VOLTE: CapabilityId = CapabilityId("ctl.ims.volte")
    val IMS_VOWIFI: CapabilityId = CapabilityId("ctl.ims.vowifi")
    val TRANSPARENCY_ENABLE: CapabilityId = CapabilityId("ctl.transparency.enable")
    val N1_MODE_CONTROL: CapabilityId = CapabilityId("ctl.n1.mode")
    val SUCI_PROFILE: CapabilityId = CapabilityId("obs.sim.suci_profile")
}

/**
 * Adds the root binder toggle actions to the action plug-ins: require encryption, VoLTE and Wi-Fi
 * calling control and transparency events. Each action has its own memory file in the no-backup
 * folder. N1 mode is not here: the phone service has no N1 mode method (only the radio HAL has
 * one), so the 5G mode feature comes from an OEM module instead.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RootToggleModule {
    @BindsOptionalOf
    abstract fun trustedWifi(): TrustedWifi

    /** The hook of the phone process, when the app binds one. It is the first path of each toggle write. */
    @BindsOptionalOf
    abstract fun hookToggles(): HookTogglePort

    /** The guard of the phone process, when the app binds one. The toggle actions hold their values there. */
    @BindsOptionalOf
    abstract fun settingGuard(): SettingGuardPort

    /** The drift holds of the reconciler, when the app binds them. A held-back action holds nothing in the phone process. */
    @BindsOptionalOf
    abstract fun heldBack(): HeldBackQuery

    companion object {
        /** The toggle port: the hook first, the root binder when the hook did nothing. */
        @Provides
        @Singleton
        fun togglePort(binder: RootBinderTogglePort, hook: Optional<HookTogglePort>): RootTogglePort =
            HookFirstTogglePort(hook.orElse(null), binder)

        /**
         * The memory file in the no-backup folder. Only the path is built here (noBackupFilesDir
         * would create the folder on the calling thread); the store creates it on its first write.
         */
        private fun memoryOf(context: Context, featureId: String): ToggleMemoryStore =
            FileToggleMemoryStore(File(File(context.dataDir, "no_backup"), "root-toggle-$featureId.txt"), Dispatchers.IO)

        @Provides
        @IntoSet
        @Singleton
        fun requireEncryption(
            @ApplicationContext context: Context,
            port: RootTogglePort,
            guard: Optional<SettingGuardPort>,
            heldBack: Optional<HeldBackQuery>,
        ): ActionPlugin = RootToggleAction(
            featureId = RootToggleFeatures.REQUIRE_ENCRYPTION_ID,
            configs = RootToggleFeatures.REQUIRE_ENCRYPTION,
            port = port,
            memory = memoryOf(context, RootToggleFeatures.REQUIRE_ENCRYPTION_ID),
            capabilities = setOf(RootToggleFeatures.CIPHER_REQUIRE),
            // The modem still allows null algorithms for emergency calls.
            signallingCost = false,
            guard = guard.orElse(null),
            heldBack = heldBack.orElse(null),
        )

        @Provides
        @IntoSet
        @Singleton
        fun volteVowifi(
            @ApplicationContext context: Context,
            port: RootTogglePort,
            trustedWifi: Optional<TrustedWifi>,
            networkTypes: NetworkTypeController,
            enable2g: RootBinderEnable2gPort,
            guard: Optional<SettingGuardPort>,
            heldBack: Optional<HeldBackQuery>,
        ): ActionPlugin = RootToggleAction(
            featureId = RootToggleFeatures.VOLTE_VOWIFI_ID,
            // Without Wi-Fi data no network counts as known.
            configs = RootToggleFeatures.volteVowifi { trustedWifi.map { !it.onTrustedWifi() }.orElse(true) },
            port = port,
            memory = memoryOf(context, RootToggleFeatures.VOLTE_VOWIFI_ID),
            capabilities = setOf(RootToggleFeatures.IMS_VOLTE, RootToggleFeatures.IMS_VOWIFI),
            signallingCost = true,
            // VoLTE off while 2G is blocked on the SIM leaves no voice: that change is refused.
            twoG = TwoGBlocked.of(networkTypes, enable2g),
            guard = guard.orElse(null),
            heldBack = heldBack.orElse(null),
        )

        @Provides
        @IntoSet
        @Singleton
        fun transparency(
            @ApplicationContext context: Context,
            port: RootTogglePort,
            guard: Optional<SettingGuardPort>,
            heldBack: Optional<HeldBackQuery>,
        ): ActionPlugin = RootToggleAction(
            featureId = RootToggleFeatures.TRANSPARENCY_ID,
            configs = RootToggleFeatures.TRANSPARENCY,
            port = port,
            memory = memoryOf(context, RootToggleFeatures.TRANSPARENCY_ID),
            capabilities = setOf(RootToggleFeatures.TRANSPARENCY_ENABLE),
            // Only indications change; the connection does not.
            signallingCost = false,
            guard = guard.orElse(null),
            heldBack = heldBack.orElse(null),
        )
    }
}
