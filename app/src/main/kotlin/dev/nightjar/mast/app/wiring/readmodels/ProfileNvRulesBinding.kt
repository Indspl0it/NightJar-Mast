package dev.nightjar.mast.app.wiring.readmodels

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.research.nv.NvEncoding
import dev.nightjar.mast.research.nv.NvPolicy
import dev.nightjar.mast.research.nv.ProfileNvRules
import javax.inject.Singleton

/**
 * [ProfileNvRules] on the device profile of this phone. Every fact comes from the profile data
 * (`nv_allowlist`), so another phone only needs its own profile.
 *
 * - Allow-listed: the path is an `nv_allowlist` entry, compared exactly.
 * - Encoding: the `nv_allowlist` encoding token, read by its first word (`u8_bool` reads as an
 *   unsigned byte). An unknown token gives no encoding: the explorer then shows hex only.
 * - Label: the last part of an allow-listed path.
 * - No profile matched (an unknown phone): no path is allow-listed. The explorer only reads.
 */
class DeviceProfileNvRules(private val profile: () -> DeviceProfile?) : ProfileNvRules {
    override fun policy(path: String): NvPolicy {
        val current = profile() ?: return NvPolicy(allowListed = false, encoding = null, label = null)
        val item = current.nvAllowList.firstOrNull { it.path == path }
        return NvPolicy(
            allowListed = item != null,
            encoding = item?.let { encodingOf(it.encoding) },
            label = item?.path?.substringAfterLast('/')?.takeIf { it.isNotEmpty() },
        )
    }

    companion object {
        /** The encoding of a profile token, or null when the token is not known. */
        fun encodingOf(token: String): NvEncoding? = when (token.lowercase().substringBefore('_')) {
            "u8" -> NvEncoding.U8
            "u16" -> NvEncoding.U16
            "u32" -> NvEncoding.U32
            "i32" -> NvEncoding.I32
            "bitmask" -> NvEncoding.BITMASK
            "ascii" -> NvEncoding.ASCII
            else -> null
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object ProfileNvRulesModule {
    @Provides
    @Singleton
    fun profileNvRules(matched: MatchedDeviceProfile): ProfileNvRules = DeviceProfileNvRules { matched.profile }
}
