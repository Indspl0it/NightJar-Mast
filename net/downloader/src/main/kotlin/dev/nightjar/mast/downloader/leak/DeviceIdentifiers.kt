package dev.nightjar.mast.downloader.leak

/**
 * The identifiers of this phone and its SIMs, as text. Each list holds the values of all SIM slots.
 * Values that are empty or have no digits are ignored. These values stay in memory in the leak
 * scanner. They are never written, logged or sent.
 */
public class DeviceIdentifierValues(
    /** Subscriber identities (IMSI), one per SIM. */
    public val imsi: List<String> = emptyList(),
    /** Device identities (IMEI), one per radio. */
    public val imei: List<String> = emptyList(),
    /** SIM serial numbers (ICCID). A trailing filler `F` is allowed. */
    public val iccid: List<String> = emptyList(),
    /** Phone numbers (MSISDN), with or without `+` and spaces. */
    public val msisdn: List<String> = emptyList(),
) {
    public companion object {
        /** No known identifiers. */
        public val NONE: DeviceIdentifierValues = DeviceIdentifierValues()
    }
}

/**
 * The source of the device identifiers. The app shell implements it with the SIM provider. It
 * throws when the identifiers cannot be read. The leak scanner then keeps the values it read
 * before, until they are too old, and after that blocks every request.
 */
public interface DeviceIdentifiers {
    /** The identifiers now. */
    public suspend fun current(): DeviceIdentifierValues
}
