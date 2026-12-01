package dev.nightjar.mast.enforcement.actions.disable_log_upload

/** The inventory of the OxygenOS 16 reference phone, as its device profile lists it. A fixture only. */
internal val REFERENCE_LOG_UPLOAD_INVENTORY: LogUploadInventory = LogUploadInventory(
    packages = listOf(
        // OEM statistics client: usage events and log files to the OEM statistics servers.
        "com.oplus.statistics.rom",
        // Google feedback: bug report and crash report upload.
        "com.google.android.feedback",
    ),
    settings = listOf(
        // The user-experience plan switch that the statistics packages read.
        UploadSetting(SettingNamespace.SYSTEM, "oplus_customize_cta_user_experience", "0"),
        // The standard bug report shortcut switch.
        UploadSetting(SettingNamespace.GLOBAL, "bug_report", "0"),
    ),
)
