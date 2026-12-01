package dev.nightjar.mast.quality.static.maskbudget

/**
 * The reviewed all-level SSID budget of each bundled profile, by profile id.
 *
 * The profile schema has no budget field yet, so the budgets live here. A profile that adds an
 * all-level SSID outside its budget fails the check until a reviewer widens the budget on purpose.
 * A bundled profile with no entry here fails too.
 */
internal object MaskBudgets {

    val byProfile: Map<String, List<SsidSpan>> = mapOf(
        // The generic AOSP profile has no DIAG MSG entries (log codes only), so no all-level SSID.
        "generic-aosp" to emptyList(),
        // The generic MediaTek and Samsung Shannon profiles have log codes only and no DIAG MSG entries,
        // so they have no all-level SSID, like the generic AOSP profile.
        "generic-mediatek" to emptyList(),
        "generic-shannon" to emptyList(),
        // The generic Qualcomm profile turns on all levels only for SSID 3007 (the same entry as
        // the minimal set).
        "generic-qualcomm" to spans(3007 to 3007),
        // 33 SSIDs: the all-level entries of the standard set when this check was added.
        // Every other entry of that set turns on only some levels.
        "oneplus13-cph2649" to spans(
            5 to 5, 14 to 14, 51 to 51, 63 to 63, 65 to 65, 72 to 73, 93 to 93, 117 to 117,
            3000 to 3000, 3002 to 3005, 3007 to 3007, 4604 to 4604, 4609 to 4609, 4613 to 4613,
            4615 to 4615, 5016 to 5017, 6004 to 6004, 9511 to 9521,
        ),
    )

    private fun spans(vararg pairs: Pair<Int, Int>): List<SsidSpan> = pairs.map { SsidSpan(it.first, it.second) }
}
