package dev.nightjar.mast.dal.registry.profile

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The matcher picks the exact model with the longest fingerprint prefix, deterministically. */
class ProfileMatcherTest {

    private val phone = DeviceIdentity("TestMaker", "TM-1", "TestMaker/tm1/tm1:16/BUILD.001/1:user/release-keys")

    private fun loaded(
        id: String,
        models: List<String> = listOf("TM-1"),
        prefixes: List<String> = emptyList(),
        manufacturer: String = "TestMaker",
        version: Int = 1,
        file: String = "devices/$id.json",
    ): LoadedProfile {
        val json = ProfileFixtures.profileJson(
            id = id,
            version = version,
            manufacturer = manufacturer,
            models = models,
            prefixes = prefixes,
        )
        val result = DeviceProfileParser.parse(file, json.toByteArray())
        check(result is ProfileParseResult.Parsed) { "Fixture must parse: $result" }
        return LoadedProfile(file, result.profile)
    }

    @Test
    fun theLongestMatchingPrefixWins() {
        val short = loaded("short", prefixes = listOf("TestMaker/"))
        val long = loaded("long", prefixes = listOf("TestMaker/tm1/tm1:16/"))
        val any = loaded("any")
        assertThat(ProfileMatcher.match(phone, listOf(short, long, any))).isEqualTo(long)
        assertThat(ProfileMatcher.match(phone, listOf(any, short))).isEqualTo(short)
    }

    @Test
    fun theLongestOfSeveralPrefixesOfOneProfileCounts() {
        val multi = loaded("multi", prefixes = listOf("Other/", "TestMaker/tm1/tm1:16/BUILD"))
        val single = loaded("single", prefixes = listOf("TestMaker/tm1/tm1:16/"))
        assertThat(ProfileMatcher.prefixScore(phone, multi.profile)).isEqualTo("TestMaker/tm1/tm1:16/BUILD".length)
        assertThat(ProfileMatcher.match(phone, listOf(single, multi))).isEqualTo(multi)
    }

    @Test
    fun theModelMustMatchExactly() {
        assertThat(ProfileMatcher.match(phone, listOf(loaded("p", models = listOf("TM-10"))))).isNull()
        assertThat(ProfileMatcher.match(phone, listOf(loaded("p", models = listOf("tm-1"))))).isNull()
        assertThat(ProfileMatcher.match(phone.copy(model = "TM-1 "), listOf(loaded("p")))).isNull()
        assertThat(ProfileMatcher.match(phone, listOf(loaded("p", models = listOf("TM-2", "TM-1"))))).isNotNull()
    }

    @Test
    fun theManufacturerMatchIgnoresCase() {
        assertThat(ProfileMatcher.match(phone.copy(manufacturer = "TESTMAKER"), listOf(loaded("p")))).isNotNull()
        assertThat(ProfileMatcher.match(phone.copy(manufacturer = "OtherMaker"), listOf(loaded("p")))).isNull()
    }

    @Test
    fun aProfileWhosePrefixesAllMissDoesNotMatch() {
        val other = loaded("other", prefixes = listOf("TestMaker/tm2/"))
        assertThat(ProfileMatcher.match(phone, listOf(other))).isNull()
        assertThat(ProfileMatcher.prefixScore(phone, other.profile)).isNull()
    }

    @Test
    fun anEmptyPrefixListMatchesAnyFingerprintWithTheLowestRank() {
        val any = loaded("any")
        assertThat(ProfileMatcher.prefixScore(phone, any.profile)).isEqualTo(0)
        assertThat(ProfileMatcher.match(phone.copy(fingerprint = ""), listOf(any))).isEqualTo(any)
    }

    @Test
    fun noProfilesOrABlankIdentityGiveNoMatch() {
        assertThat(ProfileMatcher.match(phone, emptyList())).isNull()
        assertThat(ProfileMatcher.match(phone.copy(manufacturer = ""), listOf(loaded("p")))).isNull()
        assertThat(ProfileMatcher.match(phone.copy(model = " "), listOf(loaded("p", models = listOf(" "))))).isNull()
    }

    @Test
    fun tiesBreakByVersionThenIdThenFileWhateverTheInputOrder() {
        val prefix = listOf("TestMaker/tm1/")
        val v1 = loaded("alpha", prefixes = prefix, version = 1)
        val v2 = loaded("zulu", prefixes = prefix, version = 2)
        assertThat(ProfileMatcher.match(phone, listOf(v1, v2))).isEqualTo(v2)
        assertThat(ProfileMatcher.match(phone, listOf(v2, v1))).isEqualTo(v2)

        val a = loaded("alpha", prefixes = prefix)
        val b = loaded("bravo", prefixes = prefix)
        assertThat(ProfileMatcher.match(phone, listOf(b, a))).isEqualTo(a)
        assertThat(ProfileMatcher.match(phone, listOf(a, b))).isEqualTo(a)

        val first = loaded("alpha", prefixes = prefix, file = "devices/a.json")
        val second = loaded("alpha", prefixes = prefix, file = "devices/b.json")
        assertThat(ProfileMatcher.match(phone, listOf(second, first))).isEqualTo(first)
    }
}
