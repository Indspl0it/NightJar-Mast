package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.audit.LeakFinding

/**
 * The kind of sensitive value that a request held. [code] is the part after `leak:` in the
 * `blocked_reason` column of the request log. It names the kind only, never the value.
 *
 * When one token matches values of more than one kind, the kind that comes first in this list wins.
 */
public enum class LeakKind(public val code: String) {
    /** The subscriber identity of a SIM. */
    Imsi("imsi"),

    /** The device identity of the phone. */
    Imei("imei"),

    /** The serial number of a SIM. */
    Iccid("iccid"),

    /** The phone number of a SIM. */
    Msisdn("msisdn"),

    /** The text key of a cell seen in the last 30 days. */
    CellKey("cell_key"),

    /** The cell identity (CI, ECI or NCI) of a cell seen in the last 30 days. */
    CellId("cell_id"),

    /** The location area or tracking area code of a cell seen in the last 30 days. */
    AreaCode("area_code"),

    /** The physical cell identity and the channel number of one cell seen in the last 30 days. */
    PciArfcn("pci_arfcn"),

    /** A latitude or longitude of a location fix of the last 7 days, at 0.1 degree or finer. */
    Location("location"),

    /** A region file request for a region and build that no active region file job has. */
    RegionNotActive("region_not_active"),

    /** A request text that is too long to check. A text that is not checked is not safe. */
    TextTooLong("text_too_long"),
    ;

    /** The finding for the request auditor. */
    public fun finding(): LeakFinding = LeakFinding(code)
}
