package com.syncloud.party.net

data class HttpByteRange(
    val start: Long,
    val end: Long,
    val isPartial: Boolean
) {
    val contentLength: Long get() = (end - start + 1).coerceAtLeast(0L)
}

object HttpRangeParser {
    /**
     * Parses an HTTP Range header (e.g. "bytes=0-1023", "bytes=1024-", "bytes=-512").
     * Returns null if the header is missing or malformed; returns null if unsatisfiable.
     */
    fun parse(rangeHeader: String?, totalLength: Long): HttpByteRange? {
        if (totalLength <= 0L) return null
        if (rangeHeader.isNullOrBlank()) {
            return HttpByteRange(0L, totalLength - 1L, false)
        }
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
            return HttpByteRange(0L, totalLength - 1L, false)
        }
        val spec = trimmed.substring(6).substringBefore(",").trim()
        val dashIdx = spec.indexOf('-')
        if (dashIdx < 0) return null

        val startStr = spec.substring(0, dashIdx).trim()
        val endStr = spec.substring(dashIdx + 1).trim()

        return try {
            when {
                startStr.isEmpty() && endStr.isNotEmpty() -> {
                    val suffix = endStr.toLong()
                    if (suffix <= 0L) return null
                    val start = (totalLength - suffix).coerceAtLeast(0L)
                    HttpByteRange(start, totalLength - 1L, true)
                }
                startStr.isNotEmpty() && endStr.isEmpty() -> {
                    val start = startStr.toLong()
                    if (start < 0L || start >= totalLength) return null
                    HttpByteRange(start, totalLength - 1L, true)
                }
                startStr.isNotEmpty() && endStr.isNotEmpty() -> {
                    val start = startStr.toLong()
                    val end = endStr.toLong()
                    if (start < 0L || end < start || start >= totalLength) return null
                    HttpByteRange(start, end.coerceAtMost(totalLength - 1L), true)
                }
                else -> null
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}
