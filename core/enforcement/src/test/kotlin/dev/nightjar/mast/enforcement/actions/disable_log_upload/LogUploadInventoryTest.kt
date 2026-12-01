package dev.nightjar.mast.enforcement.actions.disable_log_upload

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/** Checks the shipped lists against the survey fixture of the reference phone. */
class LogUploadInventoryTest {
    private val survey: JsonObject by lazy {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(FIXTURE)) { "missing $FIXTURE" }
        Json.parseToJsonElement(stream.bufferedReader().use { it.readText() }).jsonObject
    }

    private fun packagesOf(list: String): List<JsonObject> = survey.getValue(list).jsonArray.map { it.jsonObject }

    @Test
    fun `every shipped package is a survey candidate marked safe for calls and emergency calls`() {
        val safe = packagesOf("disable_candidates")
            .filter { it.getValue("disable_safety").jsonPrimitive.content == "safe_for_calls_and_emergency" }
            .map { it.getValue("package").jsonPrimitive.content }
        assertThat(safe).containsAtLeastElementsIn(ReferencePhoneInventory.INVENTORY.packages)
    }

    @Test
    fun `the shipped settings are the survey settings that the action sets`() {
        val surveyed = packagesOf("settings").map {
            it.getValue("namespace").jsonPrimitive.content + "/" + it.getValue("key").jsonPrimitive.content
        }
        assertThat(surveyed).containsAtLeastElementsIn(ReferencePhoneInventory.INVENTORY.settings.map { it.item })
    }

    @Test
    fun `a profile list keeps the valid packages and settings only`() {
        val inventory = LogUploadInventory.fromProfileTexts(
            packages = listOf("com.example.uploader", "not a package", "com.example.uploader"),
            settings = listOf("global/bug_report=0", "bad entry"),
        )
        assertThat(inventory?.packages).containsExactly("com.example.uploader")
        assertThat(inventory?.settings?.map { it.item }).containsExactly("global/bug_report")
    }

    @Test
    fun `a NightJar package is never in an inventory`() {
        val inventory = LogUploadInventory.fromProfileTexts(
            packages = listOf("dev.nightjar.postmark", "com.example.uploader"),
            settings = emptyList(),
        )
        assertThat(inventory?.packages).containsExactly("com.example.uploader")
        assertThat(LogUploadInventory.fromProfileTexts(listOf("dev.nightjar.mast"), emptyList())).isNull()
        assertThat(runCatching { LogUploadInventory(listOf("dev.nightjar.postmark"), emptyList()) }.isFailure).isTrue()
    }

    @Test
    fun `an inventory with a package twice is not valid`() {
        val result = runCatching {
            LogUploadInventory(listOf("com.example.a", "com.example.a"), emptyList())
        }
        assertThat(result.isFailure).isTrue()
    }

    private companion object {
        const val FIXTURE = "actions/disable_log_upload/oxygenos16_inventory.json"
    }
}
