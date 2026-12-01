package dev.nightjar.mast.dal.registry.profile

/** A profile that the user picked in research mode instead of the automatic match. */
sealed interface ProfileOverride {
    /**
     * A bundled profile.
     *
     * @property profileId The id of the bundled profile.
     */
    data class Bundled(val profileId: String) : ProfileOverride

    /**
     * A profile file that the user imported. The registry checks it again each time it reads it
     * from the store, because stored data can be damaged.
     *
     * @property bytes The exact file bytes.
     */
    class Imported(val bytes: ByteArray) : ProfileOverride {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Imported && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Imported(bytes=${bytes.size} bytes)"
    }
}

/**
 * Keeps the research-mode profile override. The app binds it to the journal-free settings store:
 * the override is a user setting, not a modem change, so it has no journal entry.
 *
 * Implementations may throw on I/O errors; [DeviceProfileRegistry] catches every exception.
 */
interface ProfileOverrideStore {
    /** The saved override, or null when there is none. */
    fun load(): ProfileOverride?

    /** Saves [override] and replaces any earlier one. */
    fun save(override: ProfileOverride)

    /** Removes the saved override. Does nothing when there is none. */
    fun clear()
}

/** The result of a request to set an override. */
sealed interface OverrideResult {
    /** The override is saved. It applies while research mode is on. */
    data class Applied(val profile: LoadedProfile) : OverrideResult

    /** The override is refused and nothing changed. [problems] says why and is never empty. */
    data class Refused(val problems: List<ProfileProblem>) : OverrideResult
}

/**
 * The profile to use on this phone, with what the Health screen shows about it.
 *
 * @property profile The profile to use, or null when the caller must use the generic profile.
 * @property origin Why this profile is used.
 * @property overrideSaved True when an override is saved, also when it does not apply now.
 * @property problems Every problem to show on Health: rejected bundled files and an override that
 *   cannot apply.
 */
data class ProfileSelection(
    val profile: LoadedProfile?,
    val origin: Origin,
    val overrideSaved: Boolean,
    val problems: List<ProfileProblem>,
) {
    /** Why a profile is used. */
    enum class Origin {
        /** The automatic match picked the profile. */
        MATCHED,

        /** The user picked a bundled profile in research mode. */
        OVERRIDE_BUNDLED,

        /** The user imported the profile in research mode. */
        OVERRIDE_IMPORTED,

        /** No profile matches. The caller uses the generic profile. */
        NO_MATCH,
    }
}
