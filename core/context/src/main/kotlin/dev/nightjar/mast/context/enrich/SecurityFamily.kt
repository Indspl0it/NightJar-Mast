package dev.nightjar.mast.context.enrich

import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType

/**
 * The radio families that have their own security context. A security state that was reached in
 * one family says nothing about the protection of a message in another family: 2G ciphering does
 * not protect an LTE NAS message, and an LTE context can be cached and reused after a stay on 2G
 * without a new security mode command. So the enrichment stage uses a secure state only for
 * messages of the family in which it was reached.
 *
 * LTE and NR form one family, because their NAS contexts are mapped into each other at a change
 * between them.
 */
enum class SecurityFamily {
    GERAN,
    UTRAN,
    EPS_5GS,
    ;

    companion object {
        private val GERAN_LAYERS = setOf(Layer.LAYER_GSM_RR, Layer.LAYER_GSM_MM, Layer.LAYER_GPRS_LLC)

        /** The family of a network type, or null when it has none (unknown, Wi-Fi calling, no service). */
        fun of(netType: NetType?): SecurityFamily? = when (netType) {
            NetType.NET_TYPE_GSM -> GERAN
            NetType.NET_TYPE_UMTS -> UTRAN
            NetType.NET_TYPE_LTE,
            NetType.NET_TYPE_NR_NSA,
            NetType.NET_TYPE_NR_SA,
            NetType.NET_TYPE_NTN_NB_IOT,
            NetType.NET_TYPE_NTN_NR,
            -> EPS_5GS
            else -> null
        }

        /**
         * The family of a message on [layer] and [netType]. A 2G layer decides on its own. Else the
         * network type decides, and when it is not known, [fallback] (the current network type of
         * the SIM) does.
         */
        fun of(layer: Layer?, netType: NetType?, fallback: NetType?): SecurityFamily? {
            if (layer in GERAN_LAYERS) return GERAN
            return of(netType) ?: of(fallback)
        }
    }
}
