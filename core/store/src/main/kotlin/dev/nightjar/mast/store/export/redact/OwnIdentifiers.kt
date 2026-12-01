package dev.nightjar.mast.store.export.redact

/** The mask character of every redacted value. */
const val MASK: String = "•"

/**
 * The redaction profile of an export. The manifest records [manifestValue].
 *
 * The profile alone decides the export redaction. The local log setting that masks identifiers has
 * no effect on it.
 */
enum class RedactionProfile(val manifestValue: String) {
    /** Identifiers masked, locations rounded to 0.01 degree, raw files left out. */
    DEFAULT("default"),

    /** The user chose "Include identifiers". Only SIM manager data is still dropped. */
    UNREDACTED("unredacted"),
}

/** The kinds of own identifier that the engine finds. */
enum class IdentifierKind { IMSI, IMEI, ICCID, MSISDN }

/**
 * A subscriber identity of this device and the number of digits in its network code.
 *
 * @property imsi the subscriber identity as read from the SIM.
 * @property mncDigits 2 or 3, or null when the length of the network code is not known.
 *
 * [toString] shows only the mask and the last 2 digits, so a log line never holds the identity.
 */
data class OwnImsi(val imsi: String, val mncDigits: Int?) {
    override fun toString(): String = "OwnImsi(imsi=${logMask(imsi)}, mncDigits=$mncDigits)"
}

/**
 * One form of an own identifier that the engine searches for.
 *
 * @property kind the identifier kind.
 * @property digits the decimal digits that the engine searches for.
 * @property mask the text that replaces a match.
 *
 * [toString] shows only the mask and the last 2 digits of [digits], so a log line never holds the
 * identifier.
 */
data class OwnIdentifier(val kind: IdentifierKind, val digits: String, val mask: String) {
    override fun toString(): String = "OwnIdentifier(kind=$kind, digits=${logMask(digits)}, mask=$mask)"
}

/**
 * The form of an identifier for [Any.toString]: the mask and the last 2 characters. A value of 4
 * characters or fewer shows only the mask, so at least 3 characters always stay hidden.
 */
internal fun logMask(value: String): String =
    if (value.length > LOG_TAIL * 2) MASK + value.takeLast(LOG_TAIL) else MASK

private const val LOG_TAIL = 2

/**
 * The identifiers of this device that the default profile removes in every form: the subscriber
 * identities, device identities, SIM card numbers and phone numbers of all SIMs.
 *
 * The values are normalized: spaces, hyphens, dots, brackets and a leading plus sign are removed,
 * and an `F` filler at the end of a SIM card number is removed. A value with any other character, or
 * a value with a length outside the range of its kind, is not used and is counted in [rejected].
 * A value that occurs more than one time is used one time.
 *
 * Masks:
 * - Subscriber identity: country code, `-`, network code, then the mask and the last 2 digits, for
 *   example `001-01•01`. When the network code length is not known: country code, mask and the last
 *   2 digits.
 * - Device identity, SIM card number and phone number: the mask and the last 2 digits.
 *
 * Extra forms that are also searched for: the first 14 digits of a device identity (the form
 * without the check digit or the software version), and the last 10 digits of a phone number that
 * has more than 10 digits (the national form).
 */
class OwnIdentifiers(
    imsis: List<OwnImsi> = emptyList(),
    imeis: List<String> = emptyList(),
    iccids: List<String> = emptyList(),
    msisdns: List<String> = emptyList(),
) {
    /** Every form to search for, longest digits first. The order is the same for the same input. */
    val entries: List<OwnIdentifier>

    /** The number of values that were not used because they were not valid. */
    val rejected: Int

    init {
        val found = ArrayList<OwnIdentifier>()
        var bad = 0
        for (imsi in imsis) {
            val digits = normalize(imsi.imsi, allowFiller = false)
            if (digits == null || digits.length !in IMSI_LENGTH) {
                bad++
                continue
            }
            found += OwnIdentifier(IdentifierKind.IMSI, digits, imsiMask(digits, imsi.mncDigits))
        }
        for (imei in imeis) {
            val digits = normalize(imei, allowFiller = false)
            if (digits == null || digits.length !in IMEI_LENGTH) {
                bad++
                continue
            }
            found += OwnIdentifier(IdentifierKind.IMEI, digits, tailMask(digits))
            val core = digits.take(IMEI_CORE)
            if (core != digits) found += OwnIdentifier(IdentifierKind.IMEI, core, tailMask(core))
        }
        for (iccid in iccids) {
            val digits = normalize(iccid, allowFiller = true)
            if (digits == null || digits.length !in ICCID_LENGTH) {
                bad++
                continue
            }
            found += OwnIdentifier(IdentifierKind.ICCID, digits, tailMask(digits))
        }
        for (msisdn in msisdns) {
            val digits = normalize(msisdn, allowFiller = false)
            if (digits == null || digits.length !in MSISDN_LENGTH) {
                bad++
                continue
            }
            found += OwnIdentifier(IdentifierKind.MSISDN, digits, tailMask(digits))
            if (digits.length > NATIONAL) {
                val national = digits.takeLast(NATIONAL)
                found += OwnIdentifier(IdentifierKind.MSISDN, national, tailMask(national))
            }
        }
        entries = found
            .distinctBy { it.digits }
            .sortedWith(compareByDescending<OwnIdentifier> { it.digits.length }.thenBy { it.digits })
        rejected = bad
    }

    companion object {
        /** No own identifiers. The pattern rules still apply. */
        val NONE: OwnIdentifiers = OwnIdentifiers()

        private val IMSI_LENGTH = 6..15
        private val IMEI_LENGTH = 14..16
        private val ICCID_LENGTH = 18..22
        private val MSISDN_LENGTH = 6..15
        private const val IMEI_CORE = 14
        private const val NATIONAL = 10
        private const val MCC_DIGITS = 3
        private const val TAIL = 2
        private const val SEPARATORS = " -.()"

        /** The digits of [value], or null when it holds a character that is not allowed. */
        internal fun normalize(value: String, allowFiller: Boolean): String? {
            var text = value.trim()
            if (text.startsWith("+")) text = text.substring(1)
            if (allowFiller) text = text.trimEnd('F', 'f')
            val out = StringBuilder(text.length)
            for (c in text) {
                when {
                    c in '0'..'9' -> out.append(c)
                    c in SEPARATORS -> Unit
                    else -> return null
                }
            }
            return out.toString()
        }

        /** The mask and the last 2 digits. */
        internal fun tailMask(digits: String): String = MASK + digits.takeLast(TAIL)

        /**
         * The subscriber identity mask. At least one digit between the shown parts stays hidden: when
         * the network code would leave no hidden digit, only the country code shows. The minimum
         * length of 6 digits keeps at least one digit hidden after the country code.
         */
        private fun imsiMask(digits: String, mncDigits: Int?): String {
            val mcc = digits.take(MCC_DIGITS)
            val mnc = mncDigits?.takeIf { (it == 2 || it == 3) && digits.length > MCC_DIGITS + it + TAIL }
            return if (mnc != null) {
                mcc + "-" + digits.substring(MCC_DIGITS, MCC_DIGITS + mnc) + MASK + digits.takeLast(TAIL)
            } else {
                mcc + MASK + digits.takeLast(TAIL)
            }
        }
    }
}
