package dev.nightjar.mast.store.export.html

import android.content.Context
import android.content.res.AssetManager
import dev.nightjar.mast.store.R
import java.io.IOException

/** The text of the summary. Each entry names its string resource in `strings_export.xml`. */
enum class SummaryText(val resId: Int) {
    TITLE(R.string.export_summary_title),
    INTRO(R.string.export_summary_intro),
    RANGE(R.string.export_summary_range),
    CREATED(R.string.export_summary_created),
    REDACTED(R.string.export_summary_redacted),
    UNREDACTED(R.string.export_summary_unredacted),
    NO_INCIDENTS(R.string.export_summary_no_incidents),
    INCIDENT_HEADING(R.string.export_summary_incident_heading),
    VERDICT_LIKELY_ATTACK(R.string.export_verdict_likely_attack),
    VERDICT_WORTH_A_LOOK(R.string.export_verdict_worth_a_look),
    VERDICT_INFO(R.string.export_verdict_info),
    VERDICT_UNKNOWN(R.string.export_verdict_unknown),
    WHAT_WHERE_WHEN(R.string.export_what_where_when),
    WHAT_WHERE_WHEN_OPEN(R.string.export_what_where_when_open),
    SIM_UNKNOWN(R.string.export_sim_unknown),
    NETWORK_UNKNOWN(R.string.export_network_unknown),
    NETWORK_ON(R.string.export_network_on),
    NETWORK_TYPE_ONLY(R.string.export_network_type_only),
    NET_SATELLITE(R.string.export_net_satellite),
    KIND_FORCED_2G(R.string.export_kind_forced_2g),
    KIND_ENCRYPTION_OFF(R.string.export_kind_encryption_off),
    KIND_SIM_ID_ASKED(R.string.export_kind_sim_id_asked),
    KIND_UNTRUSTED_TOWER(R.string.export_kind_untrusted_tower),
    KIND_LOCKED_OUT(R.string.export_kind_locked_out),
    KIND_LOCATION_ASKED(R.string.export_kind_location_asked),
    KIND_SIM_COMMAND(R.string.export_kind_sim_command),
    KIND_FORWARDING_CHANGED(R.string.export_kind_forwarding_changed),
    KIND_MODEM_CRASHED(R.string.export_kind_modem_crashed),
    KIND_SERVICE_DROPPED(R.string.export_kind_service_dropped),
    KIND_DEVICE_INTEGRITY(R.string.export_kind_device_integrity),
    KIND_INFO(R.string.export_kind_info),
    KIND_OTHER(R.string.export_kind_other),
    CHART_HEADING(R.string.export_chart_heading),
    CHART_LADDER_SUMMARY(R.string.export_chart_ladder_summary),
    CHART_NO_DATA(R.string.export_chart_no_data),
    CHART_TIME_AXIS(R.string.export_chart_time_axis),
    EVIDENCE_HEADING(R.string.export_evidence_heading),
    EVIDENCE_STRONG(R.string.export_evidence_strong),
    EVIDENCE_MEDIUM(R.string.export_evidence_medium),
    EVIDENCE_WEAK(R.string.export_evidence_weak),
    EVIDENCE_LINE(R.string.export_evidence_line),
    EVIDENCE_NONE(R.string.export_evidence_none),
    HARMLESS_HEADING(R.string.export_harmless_heading),
    HARMLESS_GENERIC(R.string.export_harmless_generic),
    HARMLESS_FORCED_2G(R.string.export_harmless_forced_2g),
    HARMLESS_ENCRYPTION_OFF(R.string.export_harmless_encryption_off),
    HARMLESS_SIM_ID_ASKED(R.string.export_harmless_sim_id_asked),
    HARMLESS_UNTRUSTED_TOWER(R.string.export_harmless_untrusted_tower),
    HARMLESS_LOCKED_OUT(R.string.export_harmless_locked_out),
    HARMLESS_LOCATION_ASKED(R.string.export_harmless_location_asked),
    HARMLESS_SIM_COMMAND(R.string.export_harmless_sim_command),
    HARMLESS_FORWARDING_CHANGED(R.string.export_harmless_forwarding_changed),
    HARMLESS_MODEM_CRASHED(R.string.export_harmless_modem_crashed),
    HARMLESS_SERVICE_DROPPED(R.string.export_harmless_service_dropped),
    HARMLESS_DEVICE_INTEGRITY(R.string.export_harmless_device_integrity),
    ACTIONS_HEADING(R.string.export_actions_heading),
    ACTIONS_NONE(R.string.export_actions_none),
    ACTION_LINE(R.string.export_action_line),
    LIMITS_HEADING(R.string.export_limits_heading),
    LIMITS_TEXT(R.string.export_limits_text),
    VERIFY_HEADING(R.string.export_verify_heading),
    VERIFY_STEP1(R.string.export_verify_step1),
    VERIFY_STEP2(R.string.export_verify_step2),
    VERIFY_STEP3(R.string.export_verify_step3),
    VERIFY_CHAIN(R.string.export_verify_chain),
    PDF_TITLE(R.string.export_pdf_title),
    PDF_KEY_DEVICE(R.string.export_pdf_key_device),
    PDF_KEY_RANGE(R.string.export_pdf_key_range),
    PDF_KEY_CREATED(R.string.export_pdf_key_created),
    PDF_KEY_MASKING(R.string.export_pdf_key_masking),
    PDF_RANGE_SELECTION(R.string.export_pdf_range_selection),
    PDF_MASKING_ON(R.string.export_pdf_masking_on),
    PDF_MASKING_OFF(R.string.export_pdf_masking_off),
    PDF_NOT_KNOWN(R.string.export_pdf_not_known),
    PDF_NONE(R.string.export_pdf_none),
    PDF_KEY_TIME(R.string.export_pdf_key_time),
    PDF_TIME_CLOSED(R.string.export_pdf_time_closed),
    PDF_TIME_OPEN(R.string.export_pdf_time_open),
    PDF_KEY_SIM(R.string.export_pdf_key_sim),
    PDF_KEY_NETWORK(R.string.export_pdf_key_network),
    PDF_KEY_TYPE(R.string.export_pdf_key_type),
    PDF_KEY_VERDICT(R.string.export_pdf_key_verdict),
    PDF_KEY_RULE(R.string.export_pdf_key_rule),
    PDF_KEY_FINDINGS(R.string.export_pdf_key_findings),
    PDF_KEY_ACTION(R.string.export_pdf_key_action),
    PDF_CHART_CAPTION(R.string.export_pdf_chart_caption),
    ;

    companion object {
        /** The title of the incident type [kindKey]. */
        fun kind(kindKey: String): SummaryText = KINDS[kindKey]?.first ?: KIND_OTHER

        /** The harmless causes of the incident type [kindKey]: its own line, if any, then the generic line. */
        fun harmless(kindKey: String): List<SummaryText> = listOfNotNull(KINDS[kindKey]?.second, HARMLESS_GENERIC)

        private val KINDS: Map<String, Pair<SummaryText, SummaryText?>> = mapOf(
            "forced_2g" to (KIND_FORCED_2G to HARMLESS_FORCED_2G),
            "encryption_off" to (KIND_ENCRYPTION_OFF to HARMLESS_ENCRYPTION_OFF),
            "sim_id_asked" to (KIND_SIM_ID_ASKED to HARMLESS_SIM_ID_ASKED),
            "untrusted_tower" to (KIND_UNTRUSTED_TOWER to HARMLESS_UNTRUSTED_TOWER),
            "locked_out" to (KIND_LOCKED_OUT to HARMLESS_LOCKED_OUT),
            "location_asked" to (KIND_LOCATION_ASKED to HARMLESS_LOCATION_ASKED),
            "sim_command" to (KIND_SIM_COMMAND to HARMLESS_SIM_COMMAND),
            "forwarding_changed" to (KIND_FORWARDING_CHANGED to HARMLESS_FORWARDING_CHANGED),
            "modem_crashed" to (KIND_MODEM_CRASHED to HARMLESS_MODEM_CRASHED),
            "service_dropped" to (KIND_SERVICE_DROPPED to HARMLESS_SERVICE_DROPPED),
            "device_integrity" to (KIND_DEVICE_INTEGRITY to HARMLESS_DEVICE_INTEGRITY),
            "info" to (KIND_INFO to null),
        )
    }
}

/** Gives the text of the summary in the language of the device. */
fun interface SummaryStrings {
    /** The text of [text] with [args] put in. */
    fun get(text: SummaryText, vararg args: Any): String
}

/** The [SummaryStrings] of the app resources. */
class ResourceSummaryStrings(private val context: Context) : SummaryStrings {
    override fun get(text: SummaryText, vararg args: Any): String =
        if (args.isEmpty()) context.getString(text.resId) else context.getString(text.resId, *args)
}

/** Loads the summary style sheet from the app assets. */
object SummaryCss {
    /** The asset path of the style sheet. */
    const val ASSET_PATH: String = "export/summary.css"

    /** The style sheet text. */
    @Throws(IOException::class)
    fun load(assets: AssetManager): String = assets.open(ASSET_PATH).use { it.readBytes().toString(Charsets.UTF_8) }
}
