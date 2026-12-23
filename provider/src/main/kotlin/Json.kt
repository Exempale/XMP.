package io.exempale.provider

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Shared JSON accessors for the provider clients. */
internal val json = Json { ignoreUnknownKeys = true }

internal fun JsonElement.str(key: String) = jsonObject[key]?.jsonPrimitive?.contentOrNull

internal fun JsonElement.array(key: String) = (jsonObject[key] as? JsonArray).orEmpty()

internal fun JsonElement.obj(key: String) = jsonObject[key] as? JsonObject

internal fun JsonElement.bool(key: String) = jsonObject[key]?.jsonPrimitive?.booleanOrNull

internal fun JsonElement.int(key: String) = jsonObject[key]?.jsonPrimitive?.intOrNull

internal fun JsonElement.long(key: String) = jsonObject[key]?.jsonPrimitive?.longOrNull

/** Parses a duration in the common "PT#M#S" or "PT#H#M#S" form into milliseconds. */
internal fun isoDurationMs(value: String?): Long {
    if (value == null) return 0
    val body = value.removePrefix("PT").ifEmpty { return 0 }
    var seconds = 0.0
    var number = StringBuilder()
    for (c in body) {
        when (c) {
            'H' -> seconds += number.toString().toDouble() * 3600
            'M' -> seconds += number.toString().toDouble() * 60
            'S' -> seconds += number.toString().toDouble()
            else -> number.append(c)
        }
        if (c != '.' && !c.isDigit()) number = StringBuilder()
    }
    return (seconds * 1000).toLong()
}

/** Duration text like "3:45" or "1:02:03" into milliseconds. */
internal fun clockMs(text: String?): Long {
    if (text == null) return 0
    val parts = text.trim().split(":")
    if (parts.any { it.isBlank() || it.toIntOrNull() == null }) return 0
    val seconds = parts.fold(0L) { acc, p -> acc * 60 + (p.toIntOrNull() ?: 0) }
    return seconds * 1000
}

/** Loose text normalization used for cross-service track matching. */
internal fun matchText(value: String): String = value
    .lowercase(Locale.ROOT)
    .replace(Regex("\\(.*?\\)"), " ")
    .replace(Regex("\\[.*?]"), " ")
    .replace(Regex("\\b(official|video|audio|music|lyrics?|lyric|hd|hq|remastered|visualizer|ft\\b|feat\\b|full\\b|album\\b|explicit|clean|radio|edit)"), " ")
    .replace(Regex("[^a-zа-я0-9]+"), " ")
    .trim()

internal fun matchTokens(value: String): List<String> = matchText(value).split(" ").filter { it.isNotBlank() }
