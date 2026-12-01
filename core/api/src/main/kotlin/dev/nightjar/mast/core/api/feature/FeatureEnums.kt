package dev.nightjar.mast.core.api.feature

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What a feature does. The YAML value is the lower-case name.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class FeatureKind {
    /** The feature watches the radio and reports findings. @since apiLevel 1 */
    @SerialName("detector")
    DETECTOR,

    /** The feature changes modem, network or phone behaviour to protect the user. @since apiLevel 1 */
    @SerialName("enforcement")
    ENFORCEMENT,

    /** The feature is part of the app platform, for example onboarding, alerts or logs. @since apiLevel 1 */
    @SerialName("platform")
    PLATFORM,
}

/**
 * The group a feature belongs to on the screens that list features.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class FeatureCategory {
    /** Fake base station signs. @since apiLevel 1 */
    @SerialName("fake_bs")
    FAKE_BS,

    /** Identity requests and identity exposure. @since apiLevel 1 */
    @SerialName("identity")
    IDENTITY,

    /** Encryption and integrity of the radio link. @since apiLevel 1 */
    @SerialName("cipher")
    CIPHER,

    /** Network rejects. @since apiLevel 1 */
    @SerialName("reject")
    REJECT,

    /** Paging. @since apiLevel 1 */
    @SerialName("paging")
    PAGING,

    /** Location requests from the network. @since apiLevel 1 */
    @SerialName("location")
    LOCATION,

    /** SIM toolkit and SIM changes. @since apiLevel 1 */
    @SerialName("sim_stk")
    SIM_STK,

    /** Supplementary services, for example call forwarding. @since apiLevel 1 */
    @SerialName("supplementary")
    SUPPLEMENTARY,

    /** Modem health, for example crashes. @since apiLevel 1 */
    @SerialName("modem_health")
    MODEM_HEALTH,

    /** Telemetry and IMS. @since apiLevel 1 */
    @SerialName("telemetry_ims")
    TELEMETRY_IMS,

    /** Correlation of findings into incidents. @since apiLevel 1 */
    @SerialName("correlation")
    CORRELATION,

    /** Network type and encryption policy. @since apiLevel 1 */
    @SerialName("net_type_cipher_policy")
    NET_TYPE_CIPHER_POLICY,

    /** Modem setting hardening. @since apiLevel 1 */
    @SerialName("nv_hardening")
    NV_HARDENING,

    /** OEM controls. @since apiLevel 1 */
    @SerialName("oem_levers")
    OEM_LEVERS,

    /** Reactions to a detected attack. @since apiLevel 1 */
    @SerialName("reactive")
    REACTIVE,

    /** Location privacy. @since apiLevel 1 */
    @SerialName("location_privacy")
    LOCATION_PRIVACY,

    /** The confirm step for eSIM profile changes. @since apiLevel 1 */
    @SerialName("stk_mmi")
    STK_MMI,

    /** Baseband controls. @since apiLevel 1 */
    @SerialName("baseband")
    BASEBAND,

    /** Data that leaves the phone. @since apiLevel 1 */
    @SerialName("egress")
    EGRESS,

    /** Carrier configuration. @since apiLevel 1 */
    @SerialName("carrier_config")
    CARRIER_CONFIG,

    /** App platform features. @since apiLevel 1 */
    @SerialName("platform")
    PLATFORM,
}

/**
 * How far the work on a feature has gone.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class FeatureStatus {
    /** The feature works on the reference phone. @since apiLevel 1 */
    @SerialName("proven")
    PROVEN,

    /** The research shows that the feature can work. @since apiLevel 1 */
    @SerialName("feasible")
    FEASIBLE,

    /** The feature needs more research before the team can build it. @since apiLevel 1 */
    @SerialName("investigate")
    INVESTIGATE,

    /** The feature works only on phones with plain radio messages in the modem log. @since apiLevel 1 */
    @SerialName("t2_only")
    T2_ONLY,

    /** The feature is a design only. @since apiLevel 1 */
    @SerialName("design")
    DESIGN,
}

/**
 * The cost that the user accepts when a feature is on.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class CostImpact {
    /** No cost. @since apiLevel 1 */
    @SerialName("none")
    NONE,

    /** Less network coverage. @since apiLevel 1 */
    @SerialName("coverage_loss")
    COVERAGE_LOSS,

    /** A short time without service. @since apiLevel 1 */
    @SerialName("service_gap")
    SERVICE_GAP,

    /** A phone feature stops working. @since apiLevel 1 */
    @SerialName("feature_loss")
    FEATURE_LOSS,

    /** More battery use. @since apiLevel 1 */
    @SerialName("battery")
    BATTERY,
}

/**
 * How the app restores a feature.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class RevertType {
    /** There is nothing to restore. @since apiLevel 1 */
    @SerialName("none")
    NONE,

    /**
     * The app restores the saved original value itself, for example when the user switches the
     * feature off or when a timer ends. @since apiLevel 1
     */
    @SerialName("automatic")
    AUTOMATIC,

    /** The change goes away after a modem restart. @since apiLevel 1 */
    @SerialName("modem_restart")
    MODEM_RESTART,

    /** The user must confirm before the app restores the original value. @since apiLevel 1 */
    @SerialName("user_confirmed")
    USER_CONFIRMED,
}

/**
 * The group of a feature on the shield screen.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class ShieldGroup {
    /** Common protections. @since apiLevel 1 */
    @SerialName("common")
    COMMON,

    /** Modem hardening. @since apiLevel 1 */
    @SerialName("modem_hardening")
    MODEM_HARDENING,

    /** Protections that apply in some places. @since apiLevel 1 */
    @SerialName("places")
    PLACES,
}
