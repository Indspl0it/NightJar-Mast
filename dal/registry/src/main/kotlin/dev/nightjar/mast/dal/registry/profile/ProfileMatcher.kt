package dev.nightjar.mast.dal.registry.profile

/**
 * What the running phone reports about itself.
 *
 * @property manufacturer `Build.MANUFACTURER`.
 * @property model `Build.MODEL`.
 * @property fingerprint `Build.FINGERPRINT`.
 */
data class DeviceIdentity(val manufacturer: String, val model: String, val fingerprint: String)

/**
 * Picks the bundled profile for the running phone.
 *
 * A profile is a candidate when the manufacturer matches with case ignored, the model is one of its
 * models exactly, and the fingerprint starts with one of its fingerprint prefixes. A profile with an
 * empty prefix list accepts any fingerprint, with a prefix length of 0. The candidate with the
 * longest matching prefix wins.
 *
 * Two profiles that tie are a linter error, but the runtime is still deterministic: the higher
 * profile `version` wins, then the smaller profile id, then the smaller file path. The input order
 * never changes the result.
 */
object ProfileMatcher {

    /** The best profile for [identity], or null when no profile matches (the caller then uses the generic profile). */
    fun match(identity: DeviceIdentity, profiles: List<LoadedProfile>): LoadedProfile? {
        if (identity.manufacturer.isBlank() || identity.model.isBlank()) return null
        return profiles
            .mapNotNull { loaded -> prefixScore(identity, loaded.profile)?.let { Candidate(loaded, it) } }
            .minWithOrNull(RANKING)
            ?.loaded
    }

    /**
     * The length of the longest prefix of [profile] that matches [identity], 0 for a profile without
     * prefixes, or null when [profile] does not match.
     */
    internal fun prefixScore(identity: DeviceIdentity, profile: DeviceProfile): Int? {
        val match = profile.match
        if (!match.manufacturer.equals(identity.manufacturer, ignoreCase = true)) return null
        if (identity.model !in match.models) return null
        if (match.fingerprintPrefixes.isEmpty()) return 0
        return match.fingerprintPrefixes.filter { identity.fingerprint.startsWith(it) }.maxOfOrNull { it.length }
    }

    private class Candidate(val loaded: LoadedProfile, val score: Int)

    /** Best first: longest prefix, then highest version, then smallest id, then smallest path. */
    private val RANKING: Comparator<Candidate> = compareByDescending<Candidate> { it.score }
        .thenByDescending { it.loaded.profile.version }
        .thenBy { it.loaded.profile.profile }
        .thenBy { it.loaded.file }
}
