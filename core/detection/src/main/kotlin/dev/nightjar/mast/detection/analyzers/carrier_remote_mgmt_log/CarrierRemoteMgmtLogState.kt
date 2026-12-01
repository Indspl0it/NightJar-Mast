package dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * One recent row, for the de-duplication of repeated rows.
 *
 * @property key the de-duplication key of the row: its reason, and for traffic the UID and host.
 * @property atNs the time of the row, in nanoseconds of elapsed real time.
 */
internal data class RecentRow(val key: String, val atNs: Long)

/**
 * The serialised memory of the carrier remote-management log.
 *
 * @property recent the recent rows, oldest first, at most [MAX_RECENT] and one per key.
 * @property carrierPackages the packages with carrier privileges, newest last, at most
 *   [MAX_CARRIER_PACKAGES].
 * @property unfamiliarWifi true when IMS runs over a Wi-Fi network that is not familiar, false when
 *   it runs over a familiar one, null when IMS is not known to run over Wi-Fi.
 * @property lastNs the time of the last event, to see a time jump backwards.
 */
internal data class CarrierRemoteMgmtLogState(
    val recent: List<RecentRow> = emptyList(),
    val carrierPackages: List<String> = emptyList(),
    val unfamiliarWifi: Boolean? = null,
    val lastNs: Long = Long.MIN_VALUE,
) {
    /** The time of the last row with [key], or null when there is none. */
    fun lastRow(key: String): Long? = recent.firstOrNull { it.key == key }?.atNs

    /** The state with [row] as the newest row. The oldest rows go above [MAX_RECENT]. */
    fun withRow(row: RecentRow): CarrierRemoteMgmtLogState =
        copy(recent = (recent.filterNot { it.key == row.key } + row).takeLast(MAX_RECENT))

    /** The state with [packageName] as the newest carrier-privileged package. */
    fun withCarrierPackage(packageName: String): CarrierRemoteMgmtLogState =
        copy(carrierPackages = (carrierPackages - packageName + packageName).takeLast(MAX_CARRIER_PACKAGES))

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeInt(recent.size)
            for (r in recent) {
                out.writeUTF(r.key)
                out.writeLong(r.atNs)
            }
            out.writeInt(carrierPackages.size)
            for (p in carrierPackages) out.writeUTF(p)
            out.writeByte(
                when (unfamiliarWifi) {
                    null -> WIFI_UNKNOWN
                    true -> WIFI_UNFAMILIAR
                    false -> WIFI_FAMILIAR
                },
            )
            out.writeLong(lastNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1
        private const val WIFI_UNKNOWN = 0
        private const val WIFI_UNFAMILIAR = 1
        private const val WIFI_FAMILIAR = 2

        /** The most recent rows that the state keeps. */
        const val MAX_RECENT: Int = 32

        /** The most carrier-privileged packages that the state keeps. */
        const val MAX_CARRIER_PACKAGES: Int = 16

        /** The longest key or package name that the state keeps, in characters. */
        const val MAX_TEXT_CHARS: Int = 512

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): CarrierRemoteMgmtLogState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val rows = input.readInt()
                require(rows in 0..MAX_RECENT)
                val recent = List(rows) {
                    val key = input.readUTF()
                    require(key.isNotEmpty() && key.length <= MAX_TEXT_CHARS)
                    RecentRow(key, input.readLong())
                }
                val packages = input.readInt()
                require(packages in 0..MAX_CARRIER_PACKAGES)
                val carrierPackages = List(packages) {
                    input.readUTF().also { require(it.isNotEmpty() && it.length <= MAX_TEXT_CHARS) }
                }
                val wifi = when (input.readByte().toInt()) {
                    WIFI_UNKNOWN -> null
                    WIFI_UNFAMILIAR -> true
                    WIFI_FAMILIAR -> false
                    else -> throw IllegalArgumentException("bad Wi-Fi state")
                }
                val last = input.readLong()
                require(input.read() == -1)
                require(recent.map { it.key }.toSet().size == recent.size)
                require(carrierPackages.toSet().size == carrierPackages.size)
                CarrierRemoteMgmtLogState(recent, carrierPackages, wifi, last)
            }
        } catch (_: Exception) {
            CarrierRemoteMgmtLogState()
        }
    }
}
