package io.github.fermin214.moerise.data

import io.github.fermin214.moerise.domain.Note
import kotlin.time.Instant
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
fun orderedNotes(notes: List<Note>): List<Note> = notes.sortedWith { left, right ->
    compareNoteOrder(left.createTime, left.name, right.createTime, right.name)
}

fun compareNoteOrder(leftTime: String, leftName: String, rightTime: String, rightName: String): Int =
    sortableTime(rightTime).compareTo(sortableTime(leftTime)).takeUnless { it == 0 } ?: rightName.compareTo(leftName)

fun Note.isNewerThan(other: Note): Boolean =
    if (revision != 0L || other.revision != 0L) revision > other.revision
    else updateTime.isNotBlank() && other.updateTime.isNotBlank() &&
        sortableTime(updateTime) > sortableTime(other.updateTime)

private const val negativeEpochBase = 1_000_000_000_000_000_000L

@OptIn(ExperimentalTime::class)
fun sortableTime(value: String): String = runCatching {
    val instant = Instant.parse(value)
    val seconds = instant.epochSeconds
    val sec = if (seconds < 0) "-${(negativeEpochBase + seconds).toString().padStart(19, '0')}"
        else seconds.toString().padStart(20, '0')
    val nano = instant.nanosecondsOfSecond.toString().padStart(9, '0')
    "$sec.$nano"
}.getOrDefault(value)

@OptIn(ExperimentalTime::class)
fun parseSortableTime(value: String): Instant {
    val seconds = value.substringBefore('.')
    return Instant.fromEpochSeconds(
        if (seconds.startsWith('-')) seconds.drop(1).toLong() - negativeEpochBase else seconds.toLong(),
        value.substringAfter('.').toLong(),
    )
}

