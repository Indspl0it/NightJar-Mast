package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits

/**
 * The reasons of the allowed network types that the invoker may read and write. The codes are the
 * Android `ALLOWED_NETWORK_TYPES_REASON_*` values. The power and carrier reasons are never touched.
 */
enum class NetworkTypeReason(val code: Int) {
    /** `ALLOWED_NETWORK_TYPES_REASON_USER`: the reason that `cmd phone ...-for-users` uses. */
    USER(0),

    /** `ALLOWED_NETWORK_TYPES_REASON_ENABLE_2G`: carries the emergency exemption of Android. */
    ENABLE_2G(3),
    ;

    companion object {
        /** The reason for [code], or null for any other code. */
        fun of(code: Int): NetworkTypeReason? = entries.firstOrNull { it.code == code }
    }
}

/**
 * The on/off telephony settings that the invoker may read and write. Each one has a fixed list of
 * binder method names (the name changed between Android versions); the helper tries them in order
 * and calls nothing else.
 *
 * @property code the number on the wire.
 * @property perSubscription true when the binder method takes a subscription ID, so the request
 *   needs a SIM slot.
 * @property getters the binder methods that read the setting.
 * @property setters the binder methods that write the setting.
 */
enum class RootToggle(
    val code: Int,
    val perSubscription: Boolean,
    val getters: List<String>,
    val setters: List<String>,
) {
    /** Allow or refuse null ciphering and null integrity. */
    NULL_CIPHER_AND_INTEGRITY(
        1,
        perSubscription = false,
        getters = listOf("isNullCipherAndIntegrityPreferenceEnabled"),
        setters = listOf("setNullCipherAndIntegrityEnabled"),
    ),

    /** Notifications when the network asks for a cellular identifier in clear text. */
    CELLULAR_IDENTIFIER_DISCLOSURE(
        2,
        perSubscription = false,
        getters = listOf(
            "isCellularIdentifierTransparencyEnabled",
            "isCellularIdentifierDisclosureNotificationsEnabled",
        ),
        setters = listOf(
            "setCellularIdentifierTransparencyEnabled",
            "setEnableCellularIdentifierDisclosureNotifications",
        ),
    ),

    /** Notifications when the network changes the security algorithms, for example to null ciphering. */
    SECURITY_ALGORITHMS_UPDATED(
        3,
        perSubscription = false,
        getters = listOf("isSecurityAlgorithmsUpdatedEnabled", "isNullCipherNotificationsEnabled"),
        setters = listOf("setSecurityAlgorithmsUpdatedEnabled", "setNullCipherNotificationsEnabled"),
    ),

    /** The 5G standalone N1 mode of one subscription. */
    N1_MODE(4, perSubscription = true, getters = listOf("isN1ModeEnabled"), setters = listOf("setN1ModeEnabled")),

    /** The IMS voice over LTE setting (advanced calling) of one subscription. */
    IMS_VOLTE(
        5,
        perSubscription = true,
        getters = listOf("isAdvancedCallingSettingEnabled"),
        setters = listOf("setAdvancedCallingSettingEnabled"),
    ),

    /** The IMS Wi-Fi calling setting of one subscription. */
    IMS_WIFI_CALLING(
        6,
        perSubscription = true,
        getters = listOf("isVoWiFiSettingEnabled"),
        setters = listOf("setVoWiFiSettingEnabled"),
    ),
    ;

    companion object {
        /** The setting for [code], or null for any other code. */
        fun of(code: Int): RootToggle? = entries.firstOrNull { it.code == code }
    }
}

/**
 * One fixed privileged telephony call. There is no other kind of request: the helper cannot run a
 * command, open a file or call a binder method that is not in this list. Every field is checked
 * here, again in the helper, and once more by the phone service.
 */
sealed interface RootBinderRequest {
    /** The binder method family, for logs and for the list of unavailable calls. */
    val apiName: String

    /** `getAllowedNetworkTypesForReason(subId, reason)` for the subscription in SIM slot [slot]. */
    data class GetAllowedNetworkTypes(val slot: Int, val reason: NetworkTypeReason) : RootBinderRequest {
        init {
            requireSlot(slot)
        }

        override val apiName: String get() = "getAllowedNetworkTypesForReason"
    }

    /**
     * `setAllowedNetworkTypesForReason(subId, reason, mask)` for the subscription in SIM slot
     * [slot]. [mask] allows at least one type and has known bits only.
     */
    data class SetAllowedNetworkTypes(
        val slot: Int,
        val reason: NetworkTypeReason,
        val mask: Long,
    ) : RootBinderRequest {
        init {
            requireSlot(slot)
            require(mask > 0L && mask and NetworkTypeBits.ALL_KNOWN.inv() == 0L) { "Not a valid network type mask." }
        }

        override val apiName: String get() = "setAllowedNetworkTypesForReason"
    }

    /** Reads [toggle]. [slot] is set exactly when the setting is per subscription. */
    data class GetToggle(val toggle: RootToggle, val slot: Int? = null) : RootBinderRequest {
        init {
            requireToggleSlot(toggle, slot)
        }

        override val apiName: String get() = toggle.getters.first()
    }

    /** Writes [enabled] to [toggle]. [slot] is set exactly when the setting is per subscription. */
    data class SetToggle(val toggle: RootToggle, val enabled: Boolean, val slot: Int? = null) : RootBinderRequest {
        init {
            requireToggleSlot(toggle, slot)
        }

        override val apiName: String get() = toggle.setters.first()
    }

    /** Reads whether the radio of the subscription in SIM slot [slot] is on. */
    data class GetRadioPower(val slot: Int) : RootBinderRequest {
        init {
            requireSlot(slot)
        }

        override val apiName: String get() = RADIO_GETTER
    }

    /** Turns the radio of the subscription in SIM slot [slot] on. It never turns a radio off. */
    data class RadioPowerOn(val slot: Int) : RootBinderRequest {
        init {
            requireSlot(slot)
        }

        override val apiName: String get() = RADIO_SETTER
    }

    /**
     * Erases the unconditional call forwarding of the subscription in SIM slot [slot]: the fixed MMI
     * code [ERASE_UNCONDITIONAL_FORWARDING] through the MMI path of the phone service. No caller text is sent.
     * The conditional forwarding (busy, no reply, not reachable, often to voicemail) stays.
     */
    data class EraseForwarding(val slot: Int) : RootBinderRequest {
        init {
            requireSlot(slot)
        }

        override val apiName: String get() = MMI_HANDLER
    }

    /**
     * Reads whether [packageName] has carrier privileges on the subscription in SIM slot [slot]:
     * `checkCarrierPrivilegesForPackage(subId, packageName)`. A read only; the result is
     * [RootBinderResult.BoolValue], true when the status is "has access".
     */
    data class CheckCarrierPrivilege(val slot: Int, val packageName: String) : RootBinderRequest {
        init {
            requireSlot(slot)
            require(packageName.length <= RootBinderWire.MAX_PACKAGE && RootBinderWire.PACKAGE.matches(packageName)) {
                "Not a valid package name."
            }
        }

        override val apiName: String get() = CARRIER_PRIVILEGE_CHECK
    }

    /**
     * Reads the GNSS lock (`gps.gps_lock`) of the carrier configuration of the subscription in SIM
     * slot [slot]. A read only. The result is [RootBinderResult.LongValue] with the lock bits, or
     * [GPS_LOCK_ABSENT] when the configuration has no such key.
     */
    data class GetGpsLock(val slot: Int) : RootBinderRequest {
        init {
            requireSlot(slot)
        }

        override val apiName: String get() = CARRIER_CONFIG_GETTER
    }

    /**
     * Sets the GNSS lock (`gps.gps_lock`) of the subscription in SIM slot [slot] to [value] through a
     * carrier configuration override that is not persistent: `overrideConfig(subId, bundle, false)`
     * with only this key. Other override keys stay. The phone drops the override when it restarts.
     * Bit 0x1 locks the location sessions that the phone starts, bit 0x2 the network-initiated ones;
     * emergency sessions stay allowed in every value. The result is [RootBinderResult.Done].
     */
    data class SetGpsLock(val slot: Int, val value: Int) : RootBinderRequest {
        init {
            requireSlot(slot)
            require(value in 0..GPS_LOCK_MAX) { "Not a valid GNSS lock: $value" }
        }

        override val apiName: String get() = CARRIER_CONFIG_OVERRIDE
    }

    /**
     * Reads the system selection channels (the allowed bands and channels) of the subscription in
     * [slot]. The answer is [RootBinderResult.Specs]; an empty list means that the phone has no limit.
     */
    data class GetSelectionChannels(val slot: Int) : RootBinderRequest {
        init {
            requireSlot(slot)
        }

        override val apiName: String get() = SELECTION_GETTER
    }

    /**
     * Sets the system selection channels of the subscription in [slot] to [specs]. An empty list
     * removes every limit. The answer is [RootBinderResult.BoolValue]: whether the phone service
     * took the list.
     */
    data class SetSelectionChannels(val slot: Int, val specs: List<SelectionSpec>) : RootBinderRequest {
        init {
            requireSlot(slot)
            require(SelectionCodec.encode(specs) != null) { "The selection list is too long." }
        }

        override val apiName: String get() = SELECTION_SETTER
    }

    /**
     * Reads the ICCID of the SIM in [slot] as digits. The answer is [RootBinderResult.Text], or
     * [RootBinderResult.Done] when the phone service has no ICCID for the slot. The app hands the
     * digits to the bridge in one request and keeps nothing: the bridge stores only a keyed hash.
     */
    data class GetIccid(val slot: Int) : RootBinderRequest {
        init {
            requireSlot(slot)
        }

        override val apiName: String get() = SUBSCRIPTION_INFO_GETTER
    }

    /**
     * Reads whether the phone is in an emergency call now: `ITelecomService.isInEmergencyCall()`. A
     * read only, for the phone as a whole. The answer is [RootBinderResult.BoolValue]. The app has no
     * right to read this, so the helper (shell identity) answers it once for each call event.
     */
    data object GetEmergencyCall : RootBinderRequest {
        override val apiName: String get() = EMERGENCY_CALL_GETTER
    }

    companion object {
        /** The binder method of the telecom service that tells whether an emergency call is active. */
        const val EMERGENCY_CALL_GETTER: String = "isInEmergencyCall"

        /** The subscription service method that reads the subscription info of a subscription. */
        const val SUBSCRIPTION_INFO_GETTER: String = "getActiveSubscriptionInfo"

        /** The binder method that reads the carrier privilege status of a package. */
        const val CARRIER_PRIVILEGE_CHECK: String = "checkCarrierPrivilegesForPackage"

        /** The carrier configuration method that reads the configuration of a subscription. */
        const val CARRIER_CONFIG_GETTER: String = "getConfigForSubIdWithFeature"

        /** The carrier configuration method that sets an override. */
        const val CARRIER_CONFIG_OVERRIDE: String = "overrideConfig"

        /** The carrier configuration key of the GNSS lock. */
        const val GPS_LOCK_KEY: String = "gps.gps_lock"

        /** The highest GNSS lock value: both lock bits. */
        const val GPS_LOCK_MAX: Int = 3

        /** The value of [GetGpsLock] when the carrier configuration has no GNSS lock. */
        const val GPS_LOCK_ABSENT: Long = -1L

        /** The MMI code that erases the unconditional call forwarding: `##21#`. Fixed text. */
        const val ERASE_UNCONDITIONAL_FORWARDING: String = "##21#"

        /** The binder method that runs an MMI code for a subscription. */
        const val MMI_HANDLER: String = "handlePinMmiForSubscriber"

        /** The highest SIM slot index that a request may name. */
        const val MAX_SLOT: Int = 3

        /** The binder method family that reads the radio power of a subscription. */
        const val RADIO_GETTER: String = "isRadioOnForSubscriber"

        /** The binder method family that sets the radio power of a subscription. */
        const val RADIO_SETTER: String = "setRadioForSubscriber"

        /** The framework methods of the system selection channels. */
        const val SELECTION_GETTER: String = "getSystemSelectionChannels"
        const val SELECTION_SETTER: String = "setSystemSelectionChannels"
    }
}

private fun requireSlot(slot: Int) {
    require(slot in 0..RootBinderRequest.MAX_SLOT) { "Not a valid SIM slot: $slot" }
}

private fun requireToggleSlot(toggle: RootToggle, slot: Int?) {
    if (toggle.perSubscription) {
        require(slot != null) { "${toggle.name} needs a SIM slot." }
        requireSlot(slot)
    } else {
        require(slot == null) { "${toggle.name} is not per subscription." }
    }
}

/** The result of one call of [RootBinderInvoker]. */
sealed interface RootBinderResult {
    /** The call returned a number, for example a network type mask. */
    data class LongValue(val value: Long) : RootBinderResult

    /** The call returned true or false. */
    data class BoolValue(val value: Boolean) : RootBinderResult

    /** The call returned nothing and did not throw. */
    data object Done : RootBinderResult

    /** A text that the phone service reported, for example the ICCID digits. Keep it short-lived. */
    data class Text(val value: String) : RootBinderResult {
        override fun toString(): String = "Text(length=${value.length})"
    }

    /** The system selection channels that the phone service reported. Empty means no limit. */
    data class Specs(val specs: List<SelectionSpec>) : RootBinderResult

    /**
     * The call gave no result.
     *
     * @property reason one of the reason keys in [RootBinderReasons].
     * @property mayHaveRun true when the phone service may have run the call, for example after a
     *   timeout once the request was sent. False means that nothing was changed.
     * @property detail a short technical text for logs, for example the class of an exception.
     */
    data class Unavailable(val reason: String, val mayHaveRun: Boolean, val detail: String = "") : RootBinderResult
}

/** The reason keys of [RootBinderResult.Unavailable]. */
object RootBinderReasons {
    /** The binder method threw an exception. The capability shows `unavailable(api_throws)`. */
    const val API_THROWS: String = "api_throws"

    /**
     * The binder method threw `UnsupportedOperationException`: the modem of this phone does not
     * support the setting. The capability shows that reason, not a generic failure.
     */
    const val MODEM_UNSUPPORTED: String = "modem_unsupported"

    /**
     * The system service was not running at the call: its process restarts, for example after the
     * phone process crashed or was restarted. A state that passes: the method still works, and the
     * caller reports "not ready" until the event that says that the phone is ready again.
     */
    const val SERVICE_NOT_READY: String = "service_not_ready"

    /** The binder method does not exist on this Android version. */
    const val API_MISSING: String = "api_missing"

    /** No active subscription is in the SIM slot. */
    const val NO_SUBSCRIPTION: String = "no_subscription"

    /** The helper does not run as uid 0. */
    const val NEEDS_ROOT: String = "needs_root"

    /** The helper could not start, or it stopped. */
    const val HELPER_UNAVAILABLE: String = "helper_unavailable"

    /** The helper did not answer within the call timeout. */
    const val TIMEOUT: String = "timeout"

    /** The helper sent an answer that is not valid. */
    const val PROTOCOL_ERROR: String = "protocol_error"

    /** The request is not one of the fixed calls. */
    const val INVALID_REQUEST: String = "invalid_request"

    /** The old value of a setting could not be read. The change still runs. The log names this reason. */
    const val PRIOR_UNREADABLE: String = "prior_unreadable"
}
