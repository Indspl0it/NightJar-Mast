package dev.nightjar.mast.app.wiring.firewall

import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.OemValue
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.TelemetryFirewallAction
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.TelemetryTargets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The telemetry uids from the device profile.
 *
 * The profile lists the telemetry packages of the phone as data: the `telemetry_packages` text
 * list of each OEM entry, for example `oem.oplus.telemetry_packages`. Another phone needs only its
 * own profile. A profile without such a list (for example the generic profiles) has nothing to
 * block.
 *
 * Each valid package name that is installed for the current user gives its uid. Names that are not
 * package names, packages that are not installed, and uids that are not app uids are skipped.
 * Packages of other users (for example a work profile) are not seen.
 *
 * @param profile The matched device profile, or null when no profile matches. Read on [io].
 * @param uidOf The uid of an installed package for the current user, or null when it is not
 *   installed. Read on [io].
 */
class ProfileTelemetryTargets(
    private val profile: () -> DeviceProfile?,
    private val uidOf: (String) -> Int?,
    private val io: CoroutineDispatcher,
) : TelemetryTargets {

    override suspend fun uids(): Set<Int>? = withContext(io) {
        val packages = packagesOf(profile())
        packages.mapNotNullTo(LinkedHashSet()) { name ->
            uidOf(name)?.takeIf { TelemetryFirewallAction.isAppUid(it) }
        }
    }

    companion object {
        /** The OEM item that lists the telemetry packages. */
        const val ITEM: String = "telemetry_packages"

        /** The most packages that are read from one profile. */
        const val MAX_PACKAGES: Int = 64

        private const val MAX_PACKAGE_CHARS = 255
        private val PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

        /** The valid telemetry package names of [profile], without repeats, in profile order. */
        fun packagesOf(profile: DeviceProfile?): List<String> {
            if (profile == null) return emptyList()
            return profile.oem.toSortedMap().values
                .mapNotNull { items -> items[ITEM] as? OemValue.Texts }
                .flatMap { it.texts }
                .map { it.trim() }
                .filter { it.length <= MAX_PACKAGE_CHARS && PACKAGE.matches(it) }
                .distinct()
                .take(MAX_PACKAGES)
        }
    }
}
