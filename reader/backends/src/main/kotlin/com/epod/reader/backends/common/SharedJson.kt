package com.epod.reader.backends.common

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

object SharedJson {
    @OptIn(ExperimentalSerializationApi::class)
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        explicitNulls = false
        encodeDefaults = true
    }
}
