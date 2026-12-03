package dev.nightjar.mast.downloader.tiles.provide

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Rewrites a bundled MapLibre style so that it reads only local files.
 *
 * - Each vector source becomes one source per file: `pmtiles://file://` for a region file and
 *   `mbtiles://` for a box that an earlier version downloaded. Each layer of that source is
 *   repeated once per file, so every file draws with the same style.
 * - Any other source that names a network URL is removed, with its layers.
 * - Glyphs and sprite point at local assets.
 *
 * The result holds no `http` or `https` URL in a source, glyph or sprite field.
 */
public object LocalStyle {

    private val json = Json { prettyPrint = false }

    /** The key in the style `metadata` that holds the tile revision of each source. */
    public const val REVISION_KEY: String = "nightjar:tile-revisions"

    /**
     * The local style for [files]. [glyphs] and [sprite] must be `asset://` or `file://` URLs.
     * With no files, the vector layers are dropped and only the background stays.
     */
    public fun rewrite(
        template: String,
        files: List<File>,
        glyphs: String,
        sprite: String? = null,
        revisions: Map<File, Long> = emptyMap(),
    ): String {
        require(isLocal(glyphs)) { "Glyphs must be a local URL." }
        require(sprite == null || isLocal(sprite)) { "Sprite must be a local URL." }
        val style = json.parseToJsonElement(template) as? JsonObject
            ?: throw IllegalArgumentException("The style is not a JSON object.")
        val sources = style["sources"] as? JsonObject ?: JsonObject(emptyMap())
        val layers = style["layers"] as? JsonArray ?: JsonArray(emptyList())

        val newSources = LinkedHashMap<String, JsonElement>()
        val split = HashMap<String, List<String>>()
        val kept = HashSet<String>()
        val revisionOf = LinkedHashMap<String, Long>()
        for ((name, element) in sources) {
            val source = element as? JsonObject ?: continue
            when {
                source.string("type") == "vector" -> {
                    val names = files.mapIndexed { i, file ->
                        val id = "$name-${tagOf(file)}$i"
                        newSources[id] = buildJsonObject {
                            put("type", JsonPrimitive("vector"))
                            put("url", JsonPrimitive(urlOf(file)))
                        }
                        revisions[file]?.let { revisionOf[id] = it }
                        id
                    }
                    split[name] = names
                }

                !namesNetwork(source) -> {
                    newSources[name] = source
                    kept += name
                }
            }
        }

        val newLayers = ArrayList<JsonElement>()
        for (element in layers) {
            val layer = element as? JsonObject ?: continue
            val source = layer.string("source")
            when {
                source == null -> newLayers += layer

                source in kept -> newLayers += layer

                source in split -> split.getValue(source).forEachIndexed { i, id ->
                    newLayers += JsonObject(
                        layer + mapOf(
                            "id" to JsonPrimitive("${layer.string("id")}-${tagOf(files[i])}$i"),
                            "source" to JsonPrimitive(id),
                        ),
                    )
                }
            }
        }

        val out = LinkedHashMap<String, JsonElement>(style)
        out["sources"] = JsonObject(newSources)
        out["layers"] = JsonArray(newLayers)
        out["glyphs"] = JsonPrimitive(glyphs)
        if (revisionOf.isNotEmpty()) out["metadata"] = withRevisions(style["metadata"], revisionOf)
        if (sprite != null) out["sprite"] = JsonPrimitive(sprite) else out.remove("sprite")
        // Font files load from the phone only: a face with any other URL is dropped.
        style["font-faces"]?.let { faces ->
            val local = localFontFaces(faces)
            if (local != null) out["font-faces"] = local else out.remove("font-faces")
        }
        return json.encodeToString(JsonObject.serializer(), JsonObject(out))
    }

    /**
     * One style for the region files and the boxes of earlier versions together. The box layers draw
     * first, so a region file covers them where it has data. With no box file, the result is the
     * style of [regionTemplate] alone.
     */
    public fun rewriteCombined(
        regionTemplate: String,
        regionFiles: List<File>,
        legacyTemplate: String,
        legacyFiles: List<File>,
        glyphs: String,
        sprite: String? = null,
        revisions: Map<File, Long> = emptyMap(),
    ): String {
        val regionStyle = rewrite(regionTemplate, regionFiles, glyphs, sprite, revisions)
        if (legacyFiles.isEmpty()) return regionStyle
        val region = json.parseToJsonElement(regionStyle) as JsonObject
        val legacy = json.parseToJsonElement(rewrite(legacyTemplate, legacyFiles, glyphs, sprite, revisions)) as JsonObject
        val regionLayers = (region["layers"] as? JsonArray).orEmpty()
        val legacyLayers = (legacy["layers"] as? JsonArray).orEmpty()
        fun isBackground(layer: JsonElement) = (layer as? JsonObject)?.string("type") == "background"
        val merged = JsonArray(
            regionLayers.filter(::isBackground) +
                legacyLayers.filterNot(::isBackground) +
                regionLayers.filterNot(::isBackground),
        )
        val sources = LinkedHashMap<String, JsonElement>()
        (legacy["sources"] as? JsonObject)?.let { sources.putAll(it) }
        (region["sources"] as? JsonObject)?.let { sources.putAll(it) }
        val metadata = LinkedHashMap<String, JsonElement>()
        ((region["metadata"] as? JsonObject) ?: JsonObject(emptyMap())).let { metadata.putAll(it) }
        val revisionsOut = LinkedHashMap<String, JsonElement>()
        listOf(legacy, region).forEach { style ->
            ((style["metadata"] as? JsonObject)?.get(REVISION_KEY) as? JsonObject)?.let { revisionsOut.putAll(it) }
        }
        if (revisionsOut.isNotEmpty()) metadata[REVISION_KEY] = JsonObject(revisionsOut)
        val out = LinkedHashMap<String, JsonElement>(region)
        out["sources"] = JsonObject(sources)
        out["layers"] = merged
        if (metadata.isNotEmpty()) out["metadata"] = JsonObject(metadata)
        return json.encodeToString(JsonObject.serializer(), JsonObject(out))
    }

    private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())

    /** The id part of a file: `region` for a region file, `box` for a box of an earlier version. */
    private fun tagOf(file: File): String = if (file.name.endsWith(PMTILES_SUFFIX)) "region" else "box"

    private fun urlOf(file: File): String = if (file.name.endsWith(PMTILES_SUFFIX)) pmtilesUrl(file) else mbtilesUrl(file)

    private const val PMTILES_SUFFIX = ".pmtiles"

    /**
     * The `font-faces` of a style without a face whose URL is not `asset://` or `file://`. A font
     * name with no local face left is dropped. Returns null when nothing is left.
     */
    private fun localFontFaces(element: JsonElement): JsonObject? {
        val faces = element as? JsonObject ?: return null
        val out = LinkedHashMap<String, JsonElement>()
        for ((name, value) in faces) {
            val kept: JsonElement? = when (value) {
                is JsonPrimitive -> value.takeIf { it.isString && isLocal(it.content) }
                is JsonObject -> value.takeIf { faceIsLocal(it) }
                is JsonArray -> JsonArray(value.filter(::faceIsLocal)).takeIf { it.isNotEmpty() }
            }
            if (kept != null) out[name] = kept
        }
        return if (out.isEmpty()) null else JsonObject(out)
    }

    private fun faceIsLocal(face: JsonElement): Boolean = when (face) {
        is JsonPrimitive -> face.isString && isLocal(face.content)
        is JsonObject -> face.string("url")?.let(::isLocal) == true
        is JsonArray -> false
    }

    /**
     * The `metadata` of the style with the tile revision of each source whose box still downloads.
     * A revision is the count of tiles that the box holds. The map compares the revisions and reloads
     * only the sources whose revision changed, so it reads the tiles that were stored since. The
     * style spec allows any key in `metadata`.
     */
    private fun withRevisions(metadata: JsonElement?, revisions: Map<String, Long>): JsonObject {
        val base = (metadata as? JsonObject)?.toMutableMap() ?: LinkedHashMap()
        base[REVISION_KEY] = JsonObject(revisions.mapValues { JsonPrimitive(it.value) })
        return JsonObject(base)
    }

    /** The `pmtiles://file://` URL of [file]: the scheme, the file scheme, then the absolute path that starts with a slash. */
    internal fun pmtilesUrl(file: File): String {
        val path = file.absolutePath.replace('\\', '/')
        return "pmtiles://file://" + if (path.startsWith("/")) path else "/$path"
    }

    /** The `mbtiles://` URL of [file]: the scheme, then the absolute path that starts with a slash. */
    internal fun mbtilesUrl(file: File): String {
        val path = file.absolutePath.replace('\\', '/')
        return "mbtiles://" + if (path.startsWith("/")) path else "/$path"
    }

    private fun isLocal(url: String): Boolean = url.startsWith("asset://") || url.startsWith("file://")

    private fun namesNetwork(source: JsonObject): Boolean = source.values.any { hasNetworkUrl(it) }

    private fun hasNetworkUrl(element: JsonElement): Boolean = when (element) {
        is JsonPrimitive ->
            element.isString &&
                element.content.let { it.startsWith("http://") || it.startsWith("https://") }

        is JsonArray -> element.any(::hasNetworkUrl)

        is JsonObject -> element.values.any(::hasNetworkUrl)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.jsonPrimitive?.contentOrNull
}
