package com.epod.reader.backends.common

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

object IsoTimestamps {
    private const val MIN_EPOCH_SECONDS = 100_000_000L
    private const val EPOCH_SECONDS_CUTOFF = 100_000_000_000L

    fun parseEpochMs(raw: String?): Long {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            ?: return 0L
        if (text.length == 4 && text.all(Char::isDigit)) {
            val year = text.toIntOrNull()
            if (year != null && year in 1000..9999) {
                return runCatching {
                    LocalDate.of(year, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                }.getOrDefault(0L)
            }
            return 0L
        }
        if (text.length == 8 && text.all(Char::isDigit)) {
            val year = text.substring(0, 4).toIntOrNull()
            val month = text.substring(4, 6).toIntOrNull()
            val day = text.substring(6, 8).toIntOrNull()
            if (year != null && month != null && day != null && year in 1000..9999) {
                return runCatching {
                    LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                }.getOrDefault(0L)
            }
            return 0L
        }
        text.toLongOrNull()?.let { numeric ->
            if (numeric < MIN_EPOCH_SECONDS) return 0L
            return if (numeric < EPOCH_SECONDS_CUTOFF) numeric * 1000L else numeric
        }
        text.toDoubleOrNull()?.let { dbl ->
            if (!dbl.isFinite() || dbl < MIN_EPOCH_SECONDS.toDouble()) return 0L
            return if (dbl < EPOCH_SECONDS_CUTOFF.toDouble()) {
                (dbl * 1000.0).roundToLong()
            } else {
                dbl.roundToLong()
            }
        }
        val normalized = if (' ' in text && 'T' !in text) text.replaceFirst(' ', 'T') else text
        runCatching { return Instant.parse(text).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(normalized).toInstant().toEpochMilli() }
        runCatching {
            return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        runCatching {
            return LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC).toEpochMilli()
        }
        runCatching {
            return OffsetDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }
        return 0L
    }

    fun parseToEpochMs(raw: String?): Long? = parseEpochMs(raw).takeIf { it > 0L }

    fun parseJsonEpochMs(element: JsonElement?): Long {
        if (element == null || element is JsonNull) return 0L
        val prim = element as? JsonPrimitive ?: return 0L
        return parseEpochMs(prim.contentOrNull)
    }

    fun formatEpochMs(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).toString()
}
