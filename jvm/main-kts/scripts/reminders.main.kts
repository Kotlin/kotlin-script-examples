#!/usr/bin/env kotlin

// The main-kts Maven resolver needs the JVM artifact of this multiplatform library.
@file:DependsOn("io.github.alox1d:dateparser-kotlin-jvm:1.2.0")
@file:OptIn(kotlin.time.ExperimentalTime::class) // Kotlin 2.2

import io.github.alox1d.dateparser.DateParser
import kotlinx.datetime.TimeZone
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.system.exitProcess
import kotlin.time.toKotlinInstant

fun usage(): Nothing {
    System.err.println("Usage: kotlin reminders.main.kts <time-zone> [reference-instant] < reminders.txt")
    exitProcess(2)
}

if (args.size !in 1..2) usage()
val zone = runCatching { TimeZone.of(args[0]) }.getOrElse { usage() }

// Use the same reference minute for every line, even if the input spans midnight.
val start = args.getOrNull(1)?.let { runCatching { Instant.parse(it) }.getOrElse { usage() } }
val reference = (start ?: Instant.now()).truncatedTo(ChronoUnit.MINUTES).toKotlinInstant()
val parser = DateParser()

fun parseReminder(line: String): String? {
    if (line.any(Char::isISOControl)) return null
    val text = line.trim()
    val result = parser.parseDetailed(text, reference, zone).singleOrNull() ?: return null
    if (!result.hasExplicitDate || !result.hasExplicitTime) return null
    if (result.match.recurrence != null || result.match.endInstant != null) return null

    // Expect a title followed by one complete date and time at the end of the line.
    val suffix = result.matchedRanges.singleOrNull() ?: return null
    if (suffix.last != text.lastIndex || suffix.first == 0) return null
    if (!text[suffix.first - 1].isWhitespace()) return null
    return "${result.match.instant}\t${text.take(suffix.first).trimEnd()}"
}

var rejected = false
generateSequence(::readlnOrNull).forEachIndexed { index, line ->
    if (line.isBlank()) return@forEachIndexed
    val row = parseReminder(line)
    if (row != null) {
        println(row)
    } else {
        System.err.println("line ${index + 1}: expected a title followed by a date and time")
        rejected = true
    }
}
if (rejected) exitProcess(1)
