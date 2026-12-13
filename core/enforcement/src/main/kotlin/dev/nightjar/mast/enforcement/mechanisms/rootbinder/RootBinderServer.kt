package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * The telephony binder calls that the helper can make. Each function makes one fixed call.
 *
 * Functions throw [ApiMissingException] when the method does not exist on this Android version
 * (nothing was called) and [ApiThrewException] when the phone service threw.
 */
interface TelephonyCalls {
    /** The active subscription ID in SIM slot [slot], or null when there is none. */
    fun subscriptionOf(slot: Int): Int?

    fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long

    fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean

    /**
     * The mask for [reason] that the subscription database holds for [subId] (the value the phone
     * loads at SIM start), or null when the database holds none for that reason or this build does
     * not show it.
     */
    fun savedAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long? = null

    fun getToggle(toggle: RootToggle, subId: Int?): Boolean

    /** Writes the setting. Returns the boolean result of the method, or null for a void method. */
    fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean?

    /** True when an emergency call is active on the phone (any SIM). */
    fun isInEmergencyCall(): Boolean = throw ApiMissingException(RootBinderRequest.EMERGENCY_CALL_GETTER)

    /** True when the radio of subscription [subId] is on. */
    fun isRadioOn(subId: Int): Boolean = throw ApiMissingException(RootBinderRequest.RADIO_GETTER)

    /** Sets the radio of subscription [subId] to [on]. Returns the boolean result of the method. */
    fun setRadio(subId: Int, on: Boolean): Boolean? = throw ApiMissingException(RootBinderRequest.RADIO_SETTER)

    /** Runs the MMI code [dialString] for subscription [subId]. True when the phone took it as MMI. */
    fun handleMmi(subId: Int, dialString: String): Boolean = throw ApiMissingException(RootBinderRequest.MMI_HANDLER)

    /**
     * The carrier privilege status of [packageName] on subscription [subId]
     * (`TelephonyManager.CARRIER_PRIVILEGE_STATUS_*`: 1 has access, 0 no access).
     */
    fun carrierPrivilegeStatus(subId: Int, packageName: String): Int =
        throw ApiMissingException(RootBinderRequest.CARRIER_PRIVILEGE_CHECK)

    /**
     * The GNSS lock (`gps.gps_lock`) of the carrier configuration of subscription [subId], or null
     * when the configuration has no such key.
     */
    fun gpsLock(subId: Int): Int? = throw ApiMissingException(RootBinderRequest.CARRIER_CONFIG_GETTER)

    /** Sets a carrier configuration override, not persistent, with only the GNSS lock [value]. */
    fun overrideGpsLock(subId: Int, value: Int): Unit =
        throw ApiMissingException(RootBinderRequest.CARRIER_CONFIG_OVERRIDE)

    /** The system selection channels of [subId]. An empty list means that the phone has no limit. */
    fun selectionChannels(subId: Int): List<SelectionSpec> =
        throw ApiMissingException(RootBinderRequest.SELECTION_GETTER)

    /** Sets the system selection channels of [subId] and returns whether the phone service took them. */
    fun setSelectionChannels(subId: Int, specs: List<SelectionSpec>): Boolean =
        throw ApiMissingException(RootBinderRequest.SELECTION_SETTER)

    /** The ICCID of the SIM of subscription [subId] as digits, or null when the phone service has none. */
    fun iccId(subId: Int): String? = throw ApiMissingException(RootBinderRequest.SUBSCRIPTION_INFO_GETTER)
}

/** The binder method does not exist. Nothing was called. */
class ApiMissingException(method: String) : Exception("No binder method $method")

/** The phone service threw [type] (a class name). */
class ApiThrewException(val type: String) : Exception("The binder call threw $type")

/**
 * The helper side of the protocol. It runs inside the uid-0 `app_process` and answers request
 * frames one by one. It checks every request again; a request that is not one of the fixed calls
 * gets [RootBinderWire.STATUS_INVALID] and nothing runs.
 */
class RootBinderServer(
    private val calls: TelephonyCalls,
    private val isRoot: () -> Boolean,
) {
    /**
     * Answers frames from [input] on [output] until the stream ends or a frame is broken. Returns
     * the exit code: 0 at a clean end, 1 after a broken frame or a write error.
     */
    fun serve(input: InputStream, output: OutputStream): Int {
        while (true) {
            val frame = try {
                RootBinderWire.readFrame(input) ?: return 0
            } catch (e: IOException) {
                return 1
            }
            val wire = RootBinderWire.decodeRequest(frame) ?: return 1
            val response = answer(wire)
            try {
                RootBinderWire.writeFrame(output, RootBinderWire.encodeResponse(response))
            } catch (e: IOException) {
                return 1
            }
        }
    }

    /**
     * One-shot mode: answers the request message in [requestHex] (lower-case hex). Returns the
     * response message, or null when the text or the message is not valid. Nothing runs then.
     */
    fun answerOnce(requestHex: String): ByteArray? {
        val message = RootHelperCommand.bytesOfHex(requestHex) ?: return null
        val wire = RootBinderWire.decodeRequest(message) ?: return null
        return RootBinderWire.encodeResponse(answer(wire))
    }

    /** The response to one decoded request. */
    internal fun answer(wire: WireRequest): WireResponse {
        val request = RootBinderCodec.requestOf(wire)
            ?: return WireResponse(wire.id, RootBinderWire.STATUS_INVALID)
        if (safely { isRoot() } != true) return WireResponse(wire.id, RootBinderWire.STATUS_NOT_ROOT)
        return try {
            run(wire.id, request)
        } catch (e: ApiMissingException) {
            WireResponse(wire.id, RootBinderWire.STATUS_API_MISSING)
        } catch (e: ApiThrewException) {
            WireResponse(wire.id, RootBinderWire.STATUS_API_THROWS, detail = RootBinderWire.detailOf(e.type))
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            // A reflection or cast problem inside the helper: the call may not have run, but the
            // capability must not read as working.
            val detail = RootBinderWire.detailOf(e::class.java.name)
            WireResponse(wire.id, RootBinderWire.STATUS_API_THROWS, detail = detail)
        }
    }

    private fun run(id: Long, request: RootBinderRequest): WireResponse = when (request) {
        is RootBinderRequest.GetAllowedNetworkTypes -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            val mask = calls.getAllowedNetworkTypes(subId, request.reason)
            when {
                mask < 0L -> WireResponse(id, RootBinderWire.STATUS_API_THROWS, detail = "NegativeMask")
                // The phone gives its default mask until it has loaded the saved value of the SIM.
                // A mask that differs from the saved one is not the SIM's value yet: "not ready".
                savedMaskDiffers(subId, request.reason, mask) ->
                    WireResponse(id, RootBinderWire.STATUS_API_THROWS, detail = RootBinderWire.DETAIL_NOT_LOADED)
                else -> WireResponse(id, RootBinderWire.STATUS_OK, longValue = mask)
            }
        }
        is RootBinderRequest.SetAllowedNetworkTypes -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            val done = calls.setAllowedNetworkTypes(subId, request.reason, request.mask)
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = done)
        }
        is RootBinderRequest.GetToggle -> {
            val subId = request.slot?.let { calls.subscriptionOf(it) ?: return noSubscription(id) }
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = calls.getToggle(request.toggle, subId))
        }
        is RootBinderRequest.SetToggle -> {
            val subId = request.slot?.let { calls.subscriptionOf(it) ?: return noSubscription(id) }
            val result = calls.setToggle(request.toggle, subId, request.enabled)
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = result)
        }
        is RootBinderRequest.GetEmergencyCall ->
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = calls.isInEmergencyCall())
        is RootBinderRequest.GetRadioPower -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = calls.isRadioOn(subId))
        }
        is RootBinderRequest.RadioPowerOn -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            // One on command. The app waits for the radio state.
            val accepted = calls.isRadioOn(subId) || calls.setRadio(subId, true) == true
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = accepted)
        }
        is RootBinderRequest.GetIccid -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            val iccid = calls.iccId(subId)
            if (iccid == null) {
                WireResponse(id, RootBinderWire.STATUS_OK, boolValue = false)
            } else {
                WireResponse(id, RootBinderWire.STATUS_OK, boolValue = true, payload = iccid.toByteArray(Charsets.US_ASCII))
            }
        }
        is RootBinderRequest.EraseForwarding -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            val taken = calls.handleMmi(subId, RootBinderRequest.ERASE_UNCONDITIONAL_FORWARDING)
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = taken)
        }
        is RootBinderRequest.CheckCarrierPrivilege -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            val status = calls.carrierPrivilegeStatus(subId, request.packageName)
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = status == CARRIER_PRIVILEGE_HAS_ACCESS)
        }
        is RootBinderRequest.GetGpsLock -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            when (val lock = calls.gpsLock(subId)) {
                null -> WireResponse(id, RootBinderWire.STATUS_OK, boolValue = false)
                in 0..Int.MAX_VALUE -> WireResponse(id, RootBinderWire.STATUS_OK, longValue = lock.toLong(), boolValue = true)
                else -> WireResponse(id, RootBinderWire.STATUS_API_THROWS, detail = "NegativeGpsLock")
            }
        }
        is RootBinderRequest.SetGpsLock -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            calls.overrideGpsLock(subId, request.value)
            WireResponse(id, RootBinderWire.STATUS_OK)
        }
        is RootBinderRequest.GetSelectionChannels -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            val payload = SelectionCodec.encode(calls.selectionChannels(subId))
            if (payload == null) {
                WireResponse(id, RootBinderWire.STATUS_API_THROWS, detail = "SelectionTooLarge")
            } else {
                WireResponse(id, RootBinderWire.STATUS_OK, payload = payload)
            }
        }
        is RootBinderRequest.SetSelectionChannels -> {
            val subId = calls.subscriptionOf(request.slot) ?: return noSubscription(id)
            val done = calls.setSelectionChannels(subId, request.specs)
            WireResponse(id, RootBinderWire.STATUS_OK, boolValue = done)
        }
    }

    private fun noSubscription(id: Long) = WireResponse(id, RootBinderWire.STATUS_NO_SUBSCRIPTION)

    /**
     * True when the subscription database holds a mask for [reason] of [subId] that is not [mask].
     * A database that cannot be read gives false: the read stays as the phone gave it.
     */
    private fun savedMaskDiffers(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean {
        val saved = try {
            calls.savedAllowedNetworkTypes(subId, reason)
        } catch (e: ApiMissingException) {
            null
        } catch (e: ApiThrewException) {
            null
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            null
        }
        return saved != null && saved != mask
    }

    private inline fun <T> safely(block: () -> T): T? = try {
        block()
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        null
    }

    companion object {
        /** `TelephonyManager.CARRIER_PRIVILEGE_STATUS_HAS_ACCESS`. */
        const val CARRIER_PRIVILEGE_HAS_ACCESS: Int = 1
    }
}

/** Converts between [RootBinderRequest] and [WireRequest]. Both sides use it. */
internal object RootBinderCodec {
    fun wireOf(id: Long, request: RootBinderRequest): WireRequest = when (request) {
        is RootBinderRequest.GetAllowedNetworkTypes ->
            WireRequest(id, RootBinderWire.OP_GET_ALLOWED, slot = request.slot, reason = request.reason.code)
        is RootBinderRequest.SetAllowedNetworkTypes -> WireRequest(
            id,
            RootBinderWire.OP_SET_ALLOWED,
            slot = request.slot,
            reason = request.reason.code,
            mask = request.mask,
        )
        is RootBinderRequest.GetToggle ->
            WireRequest(id, RootBinderWire.OP_GET_TOGGLE, slot = request.slot, toggle = request.toggle.code)
        is RootBinderRequest.SetToggle -> WireRequest(
            id,
            RootBinderWire.OP_SET_TOGGLE,
            slot = request.slot,
            toggle = request.toggle.code,
            enabled = request.enabled,
        )
        is RootBinderRequest.GetEmergencyCall -> WireRequest(id, RootBinderWire.OP_GET_EMERGENCY_CALL)
        is RootBinderRequest.GetRadioPower -> WireRequest(id, RootBinderWire.OP_GET_RADIO, slot = request.slot)
        is RootBinderRequest.RadioPowerOn -> WireRequest(id, RootBinderWire.OP_RADIO_ON, slot = request.slot)
        is RootBinderRequest.EraseForwarding -> WireRequest(id, RootBinderWire.OP_ERASE_FORWARDING, slot = request.slot)
        is RootBinderRequest.GetIccid -> WireRequest(id, RootBinderWire.OP_GET_ICCID, slot = request.slot)
        is RootBinderRequest.CheckCarrierPrivilege -> WireRequest(
            id,
            RootBinderWire.OP_CARRIER_PRIVILEGE,
            slot = request.slot,
            packageName = request.packageName,
        )
        is RootBinderRequest.GetGpsLock -> WireRequest(id, RootBinderWire.OP_GET_GPS_LOCK, slot = request.slot)
        is RootBinderRequest.SetGpsLock ->
            WireRequest(id, RootBinderWire.OP_SET_GPS_LOCK, slot = request.slot, mask = request.value.toLong())
        is RootBinderRequest.GetSelectionChannels ->
            WireRequest(id, RootBinderWire.OP_GET_SELECTION, slot = request.slot)
        is RootBinderRequest.SetSelectionChannels -> WireRequest(
            id,
            RootBinderWire.OP_SET_SELECTION,
            slot = request.slot,
            payload = SelectionCodec.encode(request.specs),
        )
    }

    /** The request of [wire], or null when it is not exactly one of the fixed calls. */
    fun requestOf(wire: WireRequest): RootBinderRequest? = try {
        // No call carries a duration. The field stays on the wire as reserved.
        if (wire.durationMs != null) return null
        // Only the carrier privilege read carries a package name.
        if (wire.packageName != null && wire.op != RootBinderWire.OP_CARRIER_PRIVILEGE) return null
        if (wire.payload != null && wire.op != RootBinderWire.OP_SET_SELECTION) return null
        when (wire.op) {
            RootBinderWire.OP_GET_ALLOWED -> {
                if (wire.mask != null || wire.toggle != null || wire.enabled != null) return null
                RootBinderRequest.GetAllowedNetworkTypes(wire.slot ?: return null, reasonOf(wire) ?: return null)
            }
            RootBinderWire.OP_SET_ALLOWED -> {
                if (wire.toggle != null || wire.enabled != null) return null
                RootBinderRequest.SetAllowedNetworkTypes(
                    wire.slot ?: return null,
                    reasonOf(wire) ?: return null,
                    wire.mask ?: return null,
                )
            }
            RootBinderWire.OP_GET_TOGGLE -> {
                if (wire.reason != null || wire.mask != null || wire.enabled != null) return null
                RootBinderRequest.GetToggle(RootToggle.of(wire.toggle ?: return null) ?: return null, wire.slot)
            }
            RootBinderWire.OP_SET_TOGGLE -> {
                if (wire.reason != null || wire.mask != null) return null
                RootBinderRequest.SetToggle(
                    RootToggle.of(wire.toggle ?: return null) ?: return null,
                    wire.enabled ?: return null,
                    wire.slot,
                )
            }
            RootBinderWire.OP_GET_EMERGENCY_CALL -> {
                // No field at all: the read is for the phone as a whole.
                if (wire.slot != null || !onlySlot(wire)) return null
                RootBinderRequest.GetEmergencyCall
            }
            RootBinderWire.OP_GET_RADIO -> {
                if (!onlySlot(wire)) return null
                RootBinderRequest.GetRadioPower(wire.slot ?: return null)
            }
            RootBinderWire.OP_RADIO_ON -> {
                if (!onlySlot(wire)) return null
                RootBinderRequest.RadioPowerOn(wire.slot ?: return null)
            }
            RootBinderWire.OP_ERASE_FORWARDING -> {
                if (!onlySlot(wire)) return null
                RootBinderRequest.EraseForwarding(wire.slot ?: return null)
            }
            RootBinderWire.OP_GET_ICCID -> {
                if (!onlySlot(wire)) return null
                RootBinderRequest.GetIccid(wire.slot ?: return null)
            }
            RootBinderWire.OP_CARRIER_PRIVILEGE -> {
                if (!onlySlot(wire)) return null
                RootBinderRequest.CheckCarrierPrivilege(wire.slot ?: return null, wire.packageName ?: return null)
            }
            RootBinderWire.OP_GET_GPS_LOCK -> {
                if (!onlySlot(wire)) return null
                RootBinderRequest.GetGpsLock(wire.slot ?: return null)
            }
            RootBinderWire.OP_SET_GPS_LOCK -> {
                if (wire.reason != null || wire.toggle != null || wire.enabled != null) return null
                val value = wire.mask?.takeIf { it in 0L..RootBinderRequest.GPS_LOCK_MAX.toLong() } ?: return null
                RootBinderRequest.SetGpsLock(wire.slot ?: return null, value.toInt())
            }
            RootBinderWire.OP_GET_SELECTION -> {
                if (!onlySlot(wire)) return null
                RootBinderRequest.GetSelectionChannels(wire.slot ?: return null)
            }
            RootBinderWire.OP_SET_SELECTION -> {
                if (!onlySlot(wire)) return null
                RootBinderRequest.SetSelectionChannels(
                    wire.slot ?: return null,
                    SelectionCodec.decode(wire.payload ?: return null) ?: return null,
                )
            }
            else -> null
        }
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun reasonOf(wire: WireRequest): NetworkTypeReason? = wire.reason?.let(NetworkTypeReason::of)

    /** True when [wire] carries none of the network type and setting fields. */
    private fun onlySlot(wire: WireRequest): Boolean =
        wire.reason == null && wire.mask == null && wire.toggle == null && wire.enabled == null
}
