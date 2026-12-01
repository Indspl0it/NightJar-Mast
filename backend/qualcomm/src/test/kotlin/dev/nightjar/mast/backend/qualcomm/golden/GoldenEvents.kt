package dev.nightjar.mast.backend.qualcomm.golden

import com.squareup.wire.WireEnum
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PagingObserved
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.Source

/** One golden event: the bridge output for one record, as the golden file lists it. */
internal data class GoldenRow(
    val stream: String,
    val seq: Long,
    val tsElapsedNs: Long,
    val sim: Int,
    val source: String,
    val confidence: String,
    val backend: String,
    val schemaMinor: Int,
    val body: String,
    val fields: Map<String, String>,
)

/**
 * Reads the golden file, builds the events that the bridge sends, and renders received events in
 * the same form, so that a test compares the two lists line for line.
 *
 * Rendering follows the golden file: an enum is listed when it is not the unspecified value, a
 * flag when it is true, an optional value when it is present, a number when it is not 0, a text
 * when it is not empty. A field that the builder does not know fails the test, so a change of the
 * golden file is never ignored.
 */
internal object GoldenEvents {
    const val RESOURCE: String = "golden/reference.events.tsv"
    private const val COLUMNS = 10

    /** The golden rows, in file order. */
    fun load(): List<GoldenRow> {
        val stream = GoldenEvents::class.java.classLoader?.getResourceAsStream(RESOURCE)
            ?: throw IllegalStateException("Missing test resource $RESOURCE")
        return stream.bufferedReader(Charsets.UTF_8).use { parse(it.readLines()) }
    }

    /** Parses golden lines. Comment and empty lines are skipped. */
    fun parse(lines: List<String>): List<GoldenRow> = lines
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            val cells = line.split('\t')
            require(cells.size == COLUMNS) { "A golden line needs $COLUMNS columns: $line" }
            GoldenRow(
                stream = cells[0],
                seq = cells[1].toLong(),
                tsElapsedNs = cells[2].toLong(),
                sim = cells[3].toInt(),
                source = cells[4],
                confidence = cells[5],
                backend = cells[6],
                schemaMinor = cells[7].toInt(),
                body = cells[8],
                fields = parseFields(cells[9]),
            )
        }

    private fun parseFields(text: String): Map<String, String> {
        if (text.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in text.split(',')) {
            val at = pair.indexOf('=')
            require(at > 0) { "A field needs key=value: $pair" }
            out[pair.substring(0, at)] = pair.substring(at + 1)
        }
        return out
    }

    /** The event that the bridge sent for [row]. */
    fun toEvent(row: GoldenRow): NormalizedEvent {
        val f = Fields(row.fields)
        val base = NormalizedEvent(
            seq = row.seq,
            ts_elapsed_ns = row.tsElapsedNs,
            sim = row.sim,
            source = Source.valueOf(row.source),
            confidence = Confidence.valueOf(row.confidence),
            backend = row.backend,
            schema_minor = row.schemaMinor,
        )
        val event = when (row.body) {
            "PagingObserved" -> base.copy(
                paging_observed = PagingObserved(
                    net_type = f.enumOf("net_type", NetType::valueOf, NetType.NET_TYPE_UNSPECIFIED),
                    id_type = f.enumOf("id_type", IdentityType::valueOf, IdentityType.IDENTITY_TYPE_UNSPECIFIED),
                    matched_self = f.flag("matched_self"),
                ),
            )
            "SecurityModeObserved" -> base.copy(
                security_mode_observed = SecurityModeObserved(
                    layer = f.enumOf("layer", Layer::valueOf, Layer.LAYER_UNSPECIFIED),
                    net_type = f.enumOf("net_type", NetType::valueOf, NetType.NET_TYPE_UNSPECIFIED),
                    enc_alg = f.enumOf("enc_alg", CipherAlg::valueOf, CipherAlg.CIPHER_ALG_UNSPECIFIED),
                    int_alg = f.enumOf("int_alg", IntegrityAlg::valueOf, IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED),
                    ciphering_on = f.optionalFlag("ciphering_on"),
                    cs_domain = f.flag("cs_domain"),
                    accepted = f.flag("accepted"),
                    imeisv_requested = f.flag("imeisv_requested"),
                ),
            )
            "IdentityRequested" -> base.copy(
                identity_requested = IdentityRequested(
                    identity_type = f.enumOf("identity_type", IdentityType::valueOf, IdentityType.IDENTITY_TYPE_UNSPECIFIED),
                    net_type = f.enumOf("net_type", NetType::valueOf, NetType.NET_TYPE_UNSPECIFIED),
                    layer = f.enumOf("layer", Layer::valueOf, Layer.LAYER_UNSPECIFIED),
                    responded = f.flag("responded"),
                ),
            )
            "RegistrationState" -> base.copy(
                registration_state = RegistrationState(
                    net_type = f.enumOf("net_type", NetType::valueOf, NetType.NET_TYPE_UNSPECIFIED),
                    data_registered = f.flag("data_registered"),
                ),
            )
            "RejectReceived" -> base.copy(
                reject_received = RejectReceived(
                    cause = f.number("cause"),
                    net_type = f.enumOf("net_type", NetType::valueOf, NetType.NET_TYPE_UNSPECIFIED),
                ),
            )
            "NetTypeChanged" -> base.copy(
                net_type_changed = NetTypeChanged(
                    from_net_type = f.enumOf("from_net_type", NetType::valueOf, NetType.NET_TYPE_UNSPECIFIED),
                    to_net_type = f.enumOf("to_net_type", NetType::valueOf, NetType.NET_TYPE_UNSPECIFIED),
                ),
            )
            "GenericEvent" -> base.copy(
                generic_event = GenericEvent(type = f.text("type"), fields = f.prefixed("f.")),
            )
            else -> throw IllegalArgumentException("Unknown golden body ${row.body}")
        }
        f.requireAllUsed(row)
        return event
    }

    /** Renders a received [event] of [stream] in the golden form. */
    fun render(stream: String, event: NormalizedEvent): GoldenRow {
        val out = ArrayList<Pair<String, String>>()
        fun enumField(name: String, value: WireEnum) {
            if (value.value != 0) out += name to (value as Enum<*>).name
        }
        fun flag(name: String, value: Boolean) {
            if (value) out += name to "true"
        }
        fun optionalFlag(name: String, value: Boolean?) {
            if (value != null) out += name to value.toString()
        }
        fun number(name: String, value: Long) {
            if (value != 0L) out += name to value.toString()
        }
        fun optionalNumber(name: String, value: Int?) {
            if (value != null) out += name to value.toUInt().toString()
        }
        fun text(name: String, value: String) {
            if (value.isNotEmpty()) out += name to value
        }
        val body = event.paging_observed?.let { b ->
            enumField("net_type", b.net_type)
            enumField("id_type", b.id_type)
            flag("matched_self", b.matched_self)
            enumField("followed_by", b.followed_by)
            optionalNumber("aggregate_count", b.aggregate_count)
            optionalFlag("no_dds", b.no_dds)
            "PagingObserved"
        } ?: event.security_mode_observed?.let { b ->
            enumField("layer", b.layer)
            enumField("net_type", b.net_type)
            enumField("enc_alg", b.enc_alg)
            enumField("int_alg", b.int_alg)
            optionalFlag("ciphering_on", b.ciphering_on)
            flag("cs_domain", b.cs_domain)
            flag("accepted", b.accepted)
            flag("imeisv_requested", b.imeisv_requested)
            optionalFlag("aka_completed", b.aka_completed)
            enumField("anomaly", b.anomaly)
            flag("emergency_bearer", b.emergency_bearer)
            "SecurityModeObserved"
        } ?: event.identity_requested?.let { b ->
            enumField("identity_type", b.identity_type)
            flag("protected", b.protected_)
            enumField("security_state", b.security_state)
            enumField("net_type", b.net_type)
            enumField("layer", b.layer)
            enumField("procedure_context", b.procedure_context)
            flag("responded", b.responded)
            optionalNumber("suci_scheme_id", b.suci_scheme_id)
            optionalNumber("suci_len", b.suci_len)
            "IdentityRequested"
        } ?: event.registration_state?.let { b ->
            enumField("state", b.state)
            enumField("net_type", b.net_type)
            text("plmn_mcc", b.plmn_mcc)
            text("plmn_mnc", b.plmn_mnc)
            flag("roaming", b.roaming)
            flag("sim_present", b.sim_present)
            flag("data_registered", b.data_registered)
            number("duration_in_prev_ms", b.duration_in_prev_ms)
            "RegistrationState"
        } ?: event.reject_received?.let { b ->
            enumField("procedure", b.procedure)
            number("cause", b.cause.toUInt().toLong())
            flag("protected", b.protected_)
            enumField("net_type", b.net_type)
            optionalFlag("reattach_required", b.reattach_required)
            optionalNumber("t3402_s", b.t3402_s)
            enumField("protection", b.protection)
            "RejectReceived"
        } ?: event.net_type_changed?.let { b ->
            enumField("from_net_type", b.from_net_type)
            enumField("to_net_type", b.to_net_type)
            enumField("reason", b.reason)
            enumField("domain", b.domain)
            "NetTypeChanged"
        } ?: event.generic_event?.let { b ->
            text("type", b.type)
            for ((key, value) in b.fields) out += "f.$key" to value
            "GenericEvent"
        } ?: "Other"
        return GoldenRow(
            stream = stream,
            seq = event.seq,
            tsElapsedNs = event.ts_elapsed_ns,
            sim = event.sim,
            source = event.source.name,
            confidence = event.confidence.name,
            backend = event.backend,
            schemaMinor = event.schema_minor,
            body = body,
            fields = out.sortedBy { it.first }.toMap(LinkedHashMap()),
        )
    }

    /** Reads the fields of one row and remembers which keys were used. */
    private class Fields(private val values: Map<String, String>) {
        private val used = HashSet<String>()

        fun <E> enumOf(key: String, parse: (String) -> E, unset: E): E {
            val text = values[key] ?: return unset
            used += key
            return parse(text)
        }

        fun flag(key: String): Boolean {
            val text = values[key] ?: return false
            used += key
            return text.toBooleanStrict()
        }

        fun optionalFlag(key: String): Boolean? {
            val text = values[key] ?: return null
            used += key
            return text.toBooleanStrict()
        }

        fun number(key: String): Int {
            val text = values[key] ?: return 0
            used += key
            return text.toUInt().toInt()
        }

        fun text(key: String): String {
            val text = values[key] ?: return ""
            used += key
            return text
        }

        fun prefixed(prefix: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((key, value) in values) {
                if (key.startsWith(prefix)) {
                    used += key
                    out[key.removePrefix(prefix)] = value
                }
            }
            return out
        }

        fun requireAllUsed(row: GoldenRow) {
            val unknown = values.keys - used
            require(unknown.isEmpty()) { "Golden fields not handled for ${row.body}: $unknown" }
        }
    }
}
