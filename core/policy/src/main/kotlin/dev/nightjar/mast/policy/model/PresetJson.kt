package dev.nightjar.mast.policy.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** The result of reading the JSON text of a preset file. */
internal sealed interface JsonReadResult {
    data class Ok(val element: JsonElement) : JsonReadResult

    /** The text is longer than [PresetJson.MAX_CHARS]. It was not parsed. */
    data class TooLarge(val chars: Int) : JsonReadResult

    /** The text is not valid JSON. [message] is the first line of the parser message. */
    data class Malformed(val message: String) : JsonReadResult
}

/**
 * Reads the JSON text of a preset file with kotlinx.serialization. It never throws: the size is
 * checked before the parser runs, and a parser error becomes [JsonReadResult.Malformed].
 */
internal object PresetJson {
    /** The largest preset file: 256 KiB of text. The bundled presets are far smaller. */
    const val MAX_CHARS: Int = 256 * 1024

    private const val MAX_MESSAGE_CHARS = 200

    fun parse(text: String): JsonReadResult {
        if (text.length > MAX_CHARS) return JsonReadResult.TooLarge(text.length)
        return runCatching { Json.parseToJsonElement(text) }.fold(
            onSuccess = { JsonReadResult.Ok(it) },
            onFailure = { e ->
                // Only parser errors are expected here. Anything else is also turned into a
                // refusal, so that a bad file can never stop the policy engine.
                val message = e.message?.lineSequence()?.firstOrNull()?.take(MAX_MESSAGE_CHARS)
                JsonReadResult.Malformed(message ?: e.javaClass.simpleName)
            },
        )
    }
}
