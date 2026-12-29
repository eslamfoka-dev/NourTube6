package com.nourtube.app.ytdlp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.net.URI

private val jimmiJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** Hard cap for playlist/channel batch work, from the JIMMI spec: never list or enqueue more. */
const val PLAYLIST_MAX_ENTRIES = 200

/**
 * Turns yt-dlp's `--flat-playlist --dump-single-json` output into a [PlaylistAnalysis].
 *
 * Pure Kotlin, unit-tested. Returns null when the JSON is not a playlist at all (a single video
 * page has no `entries`), so the caller can fall back to [parseAnalyzedMedia]. Entries are capped
 * at [PLAYLIST_MAX_ENTRIES]; entries with neither a URL nor an id are dropped.
 */
fun parsePlaylistAnalysis(json: String, sourceUrl: String, cap: Int = PLAYLIST_MAX_ENTRIES): PlaylistAnalysis? {
    val root = runCatching { jimmiJson.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return null
    val rawEntries = root["entries"] as? JsonArray ?: return null
    val entries = rawEntries.mapNotNull { element ->
        val entry = element as? JsonObject ?: return@mapNotNull null
        val id = entry.str("id")
        val url = entry.str("url") ?: entry.str("webpage_url") ?: id?.let { "https://www.youtube.com/watch?v=$it" }
            ?: return@mapNotNull null
        PlaylistEntry(
            id = id ?: url,
            title = entry.str("title")?.takeIf { it.isNotBlank() } ?: url,
            url = url,
            durationSeconds = entry.num("duration")?.toLong(),
            thumbnailUrl = entry.str("thumbnail") ?: (entry["thumbnails"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.str("url") }
                ?.lastOrNull(),
        )
    }.take(cap.coerceIn(1, PLAYLIST_MAX_ENTRIES))
    return PlaylistAnalysis(
        sourceUrl = root.str("webpage_url") ?: sourceUrl,
        title = root.str("title"),
        uploader = root.str("uploader") ?: root.str("channel"),
        site = root.str("extractor_key") ?: root.str("extractor"),
        entries = entries,
        totalCount = root.num("playlist_count")?.toInt(),
    )
}

/**
 * Finds the media a generic web page carries, in document order: `<img>` (including `srcset`),
 * `<video>`/`<source>`, `<audio>`, and the `og:image` / `og:video` meta tags.
 *
 * Pure Kotlin (regex-based, no Android), unit-tested. Relative URLs are resolved against [pageUrl];
 * `data:` URLs and duplicates are dropped. Names come from `alt`/`title` when the page gives one,
 * else from the file name in the URL.
 */
fun parseWebMediaItems(html: String, pageUrl: String): List<WebMediaItem> {
    val base = runCatching { URI(pageUrl) }.getOrNull()
    val found = LinkedHashMap<String, WebMediaItem>()

    fun resolve(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("data:") && !it.startsWith("javascript:") } ?: return null
        return runCatching { base?.resolve(value)?.toString() ?: value }.getOrNull()
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    fun nameFor(url: String, label: String?): String =
        label?.trim()?.takeIf { it.isNotEmpty() }
            ?: url.substringBefore('?').substringAfterLast('/').ifBlank { url }
                .let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }

    fun add(url: String?, kind: WebMediaItem.Kind, label: String?) {
        val resolved = resolve(url) ?: return
        if (resolved !in found) found[resolved] = WebMediaItem(resolved, nameFor(resolved, label), kind)
    }

    // Open Graph first would break document order; meta tags live in <head>, i.e. before the body,
    // so scanning them first matches the page's own order closely enough.
    for (match in META_TAG.findAll(html)) {
        val tag = match.value
        val property = ATTR_VALUE.find(tag, "property") ?: continue
        val content = ATTR_VALUE.find(tag, "content") ?: continue
        when (property) {
            "og:image", "og:image:url" -> add(content, WebMediaItem.Kind.IMAGE, null)
            "og:video", "og:video:url" -> add(content, WebMediaItem.Kind.VIDEO, null)
            "og:audio" -> add(content, WebMediaItem.Kind.AUDIO, null)
        }
    }
    for (match in MEDIA_TAG.findAll(html)) {
        val tag = match.value
        val tagName = match.groupValues[1].lowercase()
        val label = ATTR_VALUE.find(tag, "alt") ?: ATTR_VALUE.find(tag, "title")
        when (tagName) {
            "img" -> {
                add(ATTR_VALUE.find(tag, "src"), WebMediaItem.Kind.IMAGE, label)
                // srcset: "url 480w, url2 1080w" — the last candidate is the largest.
                ATTR_VALUE.find(tag, "srcset")?.split(',')?.lastOrNull()?.trim()?.substringBefore(' ')
                    ?.let { add(it, WebMediaItem.Kind.IMAGE, label) }
            }
            "video" -> {
                add(ATTR_VALUE.find(tag, "src"), WebMediaItem.Kind.VIDEO, label)
                add(ATTR_VALUE.find(tag, "poster"), WebMediaItem.Kind.IMAGE, label)
            }
            "audio" -> add(ATTR_VALUE.find(tag, "src"), WebMediaItem.Kind.AUDIO, label)
            "source" -> {
                val type = ATTR_VALUE.find(tag, "type").orEmpty()
                val kind = when {
                    type.startsWith("image") -> WebMediaItem.Kind.IMAGE
                    type.startsWith("audio") -> WebMediaItem.Kind.AUDIO
                    else -> kindForUrl(ATTR_VALUE.find(tag, "src")) ?: WebMediaItem.Kind.VIDEO
                }
                add(ATTR_VALUE.find(tag, "src"), kind, label)
            }
        }
    }
    return found.values.toList()
}

/** Guesses a media kind from a URL's extension, for `<source>` tags with no `type`. */
internal fun kindForUrl(url: String?): WebMediaItem.Kind? {
    val ext = url?.substringBefore('?')?.substringAfterLast('.', "")?.lowercase().orEmpty()
    return when (ext) {
        "jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "avif" -> WebMediaItem.Kind.IMAGE
        "mp4", "webm", "mkv", "mov", "m4v", "ts", "m3u8" -> WebMediaItem.Kind.VIDEO
        "mp3", "m4a", "opus", "ogg", "wav", "flac", "aac" -> WebMediaItem.Kind.AUDIO
        else -> null
    }
}

private val META_TAG = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
private val MEDIA_TAG = Regex("""<(img|video|audio|source)\b[^>]*>""", RegexOption.IGNORE_CASE)
private val ATTR_VALUE = object {
    fun find(tag: String, name: String): String? =
        Regex("""\b$name\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
            .find(tag)?.let { it.groupValues[1].ifEmpty { it.groupValues[2].ifEmpty { it.groupValues[3] } } }
            ?.replace("&amp;", "&")
            ?.takeIf { it.isNotBlank() }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.num(key: String): Double? {
    val element: JsonElement = this[key] ?: return null
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.doubleOrNull ?: primitive.longOrNull?.toDouble()
}
