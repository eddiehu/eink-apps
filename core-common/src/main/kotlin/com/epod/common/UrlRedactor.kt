package com.epod.common

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun redactUrlForError(rawUrl: String, parsed: HttpUrl? = null): String {
    val httpUrl = parsed ?: rawUrl.trim().toHttpUrlOrNull()
    if (httpUrl != null) {
        return httpUrl.newBuilder()
            .username("")
            .password("")
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return ""
    val cutIdx = trimmed.indexOfAny(charArrayOf('?', '#'))
    val withoutQueryOrFrag = if (cutIdx >= 0) trimmed.substring(0, cutIdx) else trimmed
    val schemeEnd = withoutQueryOrFrag.indexOf("://")
    if (schemeEnd >= 0) {
        val authStart = schemeEnd + 3
        val slashIdx = withoutQueryOrFrag.indexOf('/', authStart)
        val authEnd = if (slashIdx >= 0) slashIdx else withoutQueryOrFrag.length
        val authority = withoutQueryOrFrag.substring(authStart, authEnd)
        val atIdx = authority.lastIndexOf('@')
        if (atIdx >= 0) {
            return withoutQueryOrFrag.substring(0, authStart) +
                authority.substring(atIdx + 1) +
                withoutQueryOrFrag.substring(authEnd)
        }
        return withoutQueryOrFrag
    }
    val authorityPrefix = if (withoutQueryOrFrag.startsWith("//")) "//" else ""
    val authorityCandidate = if (authorityPrefix.isNotEmpty()) {
        withoutQueryOrFrag.substring(2)
    } else {
        withoutQueryOrFrag
    }
    val slashIdx = authorityCandidate.indexOf('/')
    val authEnd = if (slashIdx >= 0) slashIdx else authorityCandidate.length
    val authority = authorityCandidate.substring(0, authEnd)
    val atIdx = authority.lastIndexOf('@')
    if (atIdx >= 0) {
        return authorityPrefix + authority.substring(atIdx + 1) + authorityCandidate.substring(authEnd)
    }
    return withoutQueryOrFrag
}
