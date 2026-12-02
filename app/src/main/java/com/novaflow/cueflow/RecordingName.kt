package com.novaflow.cueflow

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class RecordingNameStyle(val label: String) {
    START_TIME("Date + start time"),
    SCRIPT_TITLE("Date + script title"),
}

private val startTimeFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd_HH-mm-ss", Locale.ROOT)
private val titleWord = Regex("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}]*")

internal fun recordingName(style: RecordingNameStyle, start: LocalDateTime, title: String?): String {
    if (style == RecordingNameStyle.SCRIPT_TITLE) {
        val words = titleWord.findAll(title.orEmpty().lowercase(Locale.ROOT)).take(3).joinToString("-") { it.value }
        // Leave space in a 255-byte filesystem component for the date, suffix and extension.
        val points = minOf(50, words.codePointCount(0, words.length))
        val shortTitle = words.take(words.offsetByCodePoints(0, points)).trimEnd('-')
        if (shortTitle.isNotEmpty()) return "${start.toLocalDate()}_$shortTitle.mp4"
    }
    return "${start.format(startTimeFormat)}.mp4"
}

internal fun availableRecordingName(name: String, existing: Set<String>): String {
    val stem = name.removeSuffix(".mp4")
    var candidate = name
    var number = 2
    while (candidate.lowercase(Locale.ROOT) in existing) candidate = "$stem-${number++}.mp4"
    return candidate
}
