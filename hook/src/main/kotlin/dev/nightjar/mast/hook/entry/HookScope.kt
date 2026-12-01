package dev.nightjar.mast.hook.entry

/**
 * The processes the module may load into. Only [PHONE] is required. Each other scope enables its
 * own hooks and nothing else, so a device without it loses that feature only.
 *
 * The package lists here must match `res/values/xposed_scope.xml`; a unit test checks this. The
 * package of [OEM_SERVICE] comes from the device profiles ([HookScopeData]), not from this file.
 */
enum class HookScope private constructor(private val packageSource: () -> Set<String>, val required: Boolean) {
    PHONE(setOf("com.android.phone"), required = true),
    SYSTEM(setOf("android"), required = false),
    LPA(setOf("com.android.euicc", "com.google.android.euicc"), required = false),

    /**
     * The Qualcomm message tunnel service. Only the tunnel caller audit loads here. On the
     * reference phone the package runs in the [QTI_PHONE_PROCESS] process, on other builds in
     * its own process or in the phone process.
     */
    QCRIL_TUNNEL(setOf("com.qualcomm.qcrilmsgtunnel"), required = false),

    /**
     * The OEM radio service of the phone (the OPLUS subsystem service on the reference phone). The
     * package comes from the device profiles through the generated asset ([HookScopeData]), so no
     * OEM name is built in here. Only the OEM command loads here: the vendor HAL accepts this
     * process as a client, and the phone process is not one. It runs with the system UID.
     */
    OEM_SERVICE({ HookScopeData.current.oemServicePackages.toSet() }, required = false),
    ;

    constructor(packages: Set<String>, required: Boolean) : this({ packages }, required)

    /** The packages of this scope. */
    val packages: Set<String> get() = packageSource()

    companion object {
        /** Every package in every scope, in declaration order. */
        val allPackages: List<String> get() = entries.flatMap { it.packages }

        private const val PHONE_PROCESS = "com.android.phone"

        /** The Qualcomm telephony process. Only [QCRIL_TUNNEL] packages are in scope in it. */
        const val QTI_PHONE_PROCESS: String = "com.qti.phone"

        /**
         * The scope for a loading package, or null when it is not in scope.
         * The process must be the package's own main process, or the phone process. A
         * [QCRIL_TUNNEL] package may also run in [QTI_PHONE_PROCESS]. Any other package in those
         * processes, and any other side process, is not in scope.
         */
        fun forProcess(packageName: String?, processName: String?): HookScope? {
            if (packageName == null || processName == null) return null
            val scope = entries.firstOrNull { packageName in it.packages } ?: return null
            val inProcess = processName == packageName ||
                processName == PHONE_PROCESS ||
                (scope == QCRIL_TUNNEL && processName == QTI_PHONE_PROCESS)
            return if (inProcess) scope else null
        }
    }
}
