package dev.nightjar.mast.enforcement.actions.disable_log_upload

/**
 * The inventory of the OxygenOS 16 reference phone, as its device profile lists it. It lives in the
 * tests only: the shipped code reads the lists from the profile and has no OEM package name.
 */
internal object ReferencePhoneInventory {
    val INVENTORY: LogUploadInventory = LogUploadInventory(
        packages = listOf("com.oplus.statistics.rom", "com.google.android.feedback"),
        settings = listOf(
            UploadSetting(SettingNamespace.SYSTEM, "oplus_customize_cta_user_experience", "0"),
            UploadSetting(SettingNamespace.GLOBAL, "bug_report", "0"),
        ),
    )
}
