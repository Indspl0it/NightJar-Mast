package dev.nightjar.mast.portability

import dev.nightjar.mast.app.e2e.t5.BundledAnalyzers
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.ProviderInput
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.DeviceProfileParser
import dev.nightjar.mast.dal.registry.profile.LoadedProfile
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource
import dev.nightjar.mast.dal.registry.profile.ProfileParseResult
import dev.nightjar.mast.enforcement.descriptor.ActionDescriptor
import dev.nightjar.mast.enforcement.descriptor.ActionDescriptorLoader
import dev.nightjar.mast.enforcement.descriptor.CapabilitySnapshot
import dev.nightjar.mast.enforcement.descriptor.ActionAssetSource
import dev.nightjar.mast.enforcement.descriptor.DirectoryActionSource
import java.io.File

// Synthetic test data only: no real phone, identity or location.

/** Finds files of the repository from the working directory of the unit test, upwards. */
internal object RepoFiles {
    private const val MAX_LEVELS = 16

    /** The file or folder at [relative] below the repository root. */
    fun find(relative: String): File {
        var dir: File? = File("").absoluteFile
        var levels = 0
        while (dir != null && levels < MAX_LEVELS) {
            val candidate = File(dir, relative)
            if (candidate.exists()) return candidate
            dir = dir.parentFile
            levels++
        }
        error("$relative not found above ${File("").absolutePath}")
    }
}

/** Device profiles for the portability tests: the bundled ones and the synthetic test vendor. */
internal object Profiles {
    /** The synthetic profile. It lives with the static checks and never ships in the app. */
    const val TEST_VENDOR_PATH: String = "quality/static/src/test/resources/profiles/test-vendor.yaml"

    /** The folder of the bundled device profiles. */
    const val DEVICES_DIR: String = "profiles/src/main/assets/devices"

    /** The profile ID, backend ID and chipset of the synthetic vendor. */
    const val TEST_VENDOR_ID: String = "test-vendor"
    const val TEST_VENDOR_BACKEND: String = "test_vendor"

    /** Parses the profile file at [relative] with the production parser, or fails the test. */
    fun load(relative: String): LoadedProfile {
        val file = RepoFiles.find(relative)
        check(file.isFile) { "$relative is not a file." }
        check(file.length() <= DeviceProfileParser.MAX_PROFILE_BYTES) { "$relative is too large." }
        val result = DeviceProfileParser.parse(file.name, file.readBytes())
        if (result is ProfileParseResult.Parsed) return LoadedProfile(file.name, result.profile)
        throw AssertionError("$relative is not a valid device profile: $result")
    }

    /** The bundled profile with the ID [profileId]. */
    fun bundled(profileId: String): LoadedProfile = load("$DEVICES_DIR/$profileId.json")

    /** The folder of the bundled chipset files. */
    const val CHIPSETS_DIR: String = "profiles/src/main/assets/chipsets"

    /** The bundled chipset families, read with the production loader (no signature check on plain files). */
    fun chipsets(): ChipsetCatalog {
        val folder = RepoFiles.find(CHIPSETS_DIR)
        val source = object : ProfileAssetSource {
            override fun list(dir: String): List<String> = folder.list()?.toList().orEmpty()
            override fun read(path: String, maxBytes: Int): AssetRead {
                val file = File(folder, path.substringAfterLast('/'))
                if (!file.isFile) return AssetRead.Absent
                return if (file.length() > maxBytes) AssetRead.TooLarge else AssetRead.Bytes(file.readBytes())
            }
        }
        val load = ChipsetCatalog.load(source, verifier = null, requireSignature = false)
        check(load.rejected.isEmpty()) { "A bundled chipset file is not valid: ${load.rejected}" }
        return ChipsetCatalog.of(load.chipsets)
    }

    /** The synthetic test vendor profile. */
    fun testVendor(): LoadedProfile = load(TEST_VENDOR_PATH)
}

/** Backends and extensions as the capability merge sees them. */
internal object Providers {
    /** A claim that a probe on the phone confirmed. */
    fun available(): Availability = Availability(
        status = AvailabilityStatus.AVAILABLE,
        reasonKey = MergeReasons.AVAILABLE,
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )

    /** A provider [id] of [kind] that claims every capability in [ids] as available. */
    fun of(id: String, kind: ProviderKind, ids: Collection<CapabilityId>): ProviderInput {
        val claims = ids.distinct().associateWith { available() }
        return ProviderInput(
            meta = PluginMeta(
                id = id,
                version = 1,
                apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
                requires = emptySet(),
                provides = claims.keys,
            ),
            kind = kind,
            claims = claims,
        )
    }
}

/** Every feature that the app ships: the analyzer features and the enforcement actions. */
internal object ShippedFeatures {
    /** The asset folders that hold action descriptors: the enforcement runtime and the OEM module. */
    val ACTION_DIRS: List<String> = listOf(
        "core/enforcement/src/main/assets/actions",
        "oem/oplus/src/main/assets/actions",
    )

    /** The descriptor files of every module, as the merged app assets list them. */
    fun actionSource(): ActionAssetSource = ActionAssetSource {
        ACTION_DIRS.flatMap { DirectoryActionSource(RepoFiles.find(it)).list() }
    }

    /** The feature of each bundled analyzer descriptor, in file name order. */
    fun analyzerFeatures(): List<FeatureDescriptor> = BundledAnalyzers.all().values.map(BundledAnalyzers::featureOf)

    /** Every bundled enforcement action that the production loader accepts, in file name order. */
    fun actions(): List<ActionDescriptor> =
        ActionDescriptorLoader(actionSource()).load().descriptors
}

/** The capability state of [registry] in the form that the action resolver reads. */
internal fun CapabilityRegistry.snapshot(): CapabilitySnapshot =
    CapabilitySnapshot(availability.value.mapValues { it.value.availability }, inputs.install.level)
