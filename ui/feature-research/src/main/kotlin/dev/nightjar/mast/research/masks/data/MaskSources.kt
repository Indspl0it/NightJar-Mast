package dev.nightjar.mast.research.masks.data

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import java.util.Optional
import javax.inject.Inject

/** Where a preset comes from. */
enum class PresetOrigin {
    /** A mask set of the device profile: minimal, standard or research. */
    PROFILE,

    /** A preset that NightJar ships. */
    BUILT_IN,

    /** A template file of the OEM, read from the phone. */
    TEMPLATE,
}

/** A named mask to start from. */
data class MaskPreset(val id: String, val origin: PresetOrigin, val mask: DiagMask)

/** The mask sets of the device profile. The profile module binds it. */
interface ProfileMaskSets {
    /** The profile mask sets by name, for example `minimal`, `standard` and `research`. */
    suspend fun maskSets(): Map<String, DiagMask>
}

/**
 * The template files of the OEM, through a read-only bridge file read. The bridge client
 * binds it. It only reads; it has no write call.
 */
interface MaskTemplateFiles {
    /** The paths of the template files, for example under `/odm/etc`. */
    suspend fun list(): List<String>

    /** The bytes of [path], at most [maxBytes]. Null when the file cannot be read. */
    suspend fun read(path: String, maxBytes: Int): ByteArray?
}

/** The last observed rate per log code, in frames per second. The bridge health module binds it. */
interface ObservedRates {
    suspend fun perLogCode(): Map<Int, Double>
}

/** The result of applying a mask set or of putting the original mask back. */
enum class MaskTrialResult {
    /** The mask is on. It stays on until the user puts the original back or the bridge session ends. */
    APPLIED,

    /** The original mask is back. */
    PUT_BACK,

    /** The bridge refused the mask. The original mask stays. */
    REFUSED,

    /** The mask did not apply (no bridge, time-out or error). The original mask stays. */
    FAILED,

    /** The put-back failed. The bridge restores the original mask when it stops. */
    PUT_BACK_FAILED,
}

/**
 * Applies a mask set of the device profile on the modem through the bridge. The mask stays on
 * until the user puts the original back, or until the bridge session ends: the bridge then
 * restores the original mask. No timer puts it back. The app binds it.
 *
 * The bridge applies only the named mask sets of its profile (`minimal`, `standard`, `research`);
 * it refuses a custom mask.
 */
interface MaskTrial {
    /** The mask set names that [apply] accepts. */
    val setNames: Set<String>

    /** Applies the profile mask set [setName]. */
    suspend fun apply(setName: String): MaskTrialResult

    /** Puts the original mask back. */
    suspend fun putBack(): MaskTrialResult
}

/** The result of a template import. */
sealed interface ImportResult {
    data class Imported(val preset: MaskPreset, val skippedFrames: Int) : ImportResult

    /** The file has no usable mask frame. */
    data object NoMask : ImportResult

    data object TooLarge : ImportResult

    data object ReadFailed : ImportResult

    data object NotAvailable : ImportResult
}

/**
 * The presets and templates of the mask editor. Every part is an optional binding. Nothing here
 * applies a mask to the modem: [MaskTrial] does that.
 */
class MaskLibrary @Inject constructor(
    private val profile: Optional<ProfileMaskSets>,
    private val templates: Optional<MaskTemplateFiles>,
    private val rates: Optional<ObservedRates>,
) {
    val hasTemplates: Boolean get() = templates.isPresent
    val hasRates: Boolean get() = rates.isPresent

    /** The profile presets, then the built-in presets. A failing profile gives only the built-in ones. */
    suspend fun presets(): List<MaskPreset> {
        val fromProfile = if (profile.isPresent) {
            safe { profile.get().maskSets() }.orEmpty().entries
                .sortedWith(compareBy<Map.Entry<String, DiagMask>>({ profileRank(it.key) }, { it.key }))
                .map { (name, mask) -> MaskPreset("profile:$name", PresetOrigin.PROFILE, mask.copy(name = name).normalized()) }
        } else {
            emptyList()
        }
        return fromProfile + MaskPresets.builtIn()
    }

    /** The template file paths that end in `.cfg`, sorted. Empty without a template source. */
    suspend fun templatePaths(): List<String> =
        if (!templates.isPresent) {
            emptyList()
        } else {
            safe { templates.get().list() }.orEmpty().filter { it.endsWith(CFG, ignoreCase = true) }.distinct().sorted()
        }

    /** Reads and parses the template at [path]. */
    suspend fun import(path: String): ImportResult {
        if (!templates.isPresent) return ImportResult.NotAvailable
        val bytes = safe { templates.get().read(path, DiagCfgParser.MAX_FILE_BYTES + 1) } ?: return ImportResult.ReadFailed
        val result = DiagCfgParser.parse(path.substringAfterLast('/'), bytes)
        return when {
            result.tooLarge -> ImportResult.TooLarge
            result.mask.isEmpty -> ImportResult.NoMask
            else -> ImportResult.Imported(MaskPreset("template:$path", PresetOrigin.TEMPLATE, result.mask), result.skipped)
        }
    }

    /** The estimate of [mask], or null without observed rates. */
    suspend fun estimate(mask: DiagMask): RateEstimate? =
        if (!rates.isPresent) null else safe { rates.get().perLogCode() }?.let { RateEstimate.of(mask, it) }

    private suspend fun <T> safe(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val CFG = ".cfg"
        val PROFILE_ORDER = listOf("minimal", "standard", "research")

        fun profileRank(name: String): Int = PROFILE_ORDER.indexOf(name).let { if (it < 0) Int.MAX_VALUE else it }
    }
}

/** The mask sources. Until other modules bind them, the editor offers only the built-in presets. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class MaskSourcesModule {
    @BindsOptionalOf
    abstract fun profile(): ProfileMaskSets

    @BindsOptionalOf
    abstract fun templates(): MaskTemplateFiles

    @BindsOptionalOf
    abstract fun rates(): ObservedRates

    @BindsOptionalOf
    abstract fun trial(): MaskTrial
}
