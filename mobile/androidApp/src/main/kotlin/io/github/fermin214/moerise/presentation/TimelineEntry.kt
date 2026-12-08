package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.DraftEntity
import io.github.fermin214.moerise.data.compareNoteOrder
import io.github.fermin214.moerise.data.noteName
import io.github.fermin214.moerise.data.projectedNote
import io.github.fermin214.moerise.domain.Note
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

sealed interface TimelineEntry {
    val key: String
    data class Remote(val note: Note, override val key: String = note.name) : TimelineEntry
    data class Local(val draft: DraftEntity, override val key: String = draft.noteName, val projected: Note? = null) : TimelineEntry

    val actionNote: Note get() = when (this) {
        is Remote -> note
        is Local -> projected ?: draft.projectedNote()
    }
}

internal fun List<TimelineEntry>.withoutDeleting(action: NoteDetailState): List<TimelineEntry> {
    if (!action.deleting) return this
    return filterNot {
        when (it) {
            is TimelineEntry.Remote -> it.note.name == action.name
            is TimelineEntry.Local -> it.draft.targetName == action.name
        }
    }
}

internal fun applyStateActions(
    notes: List<Note>, actions: Map<String, NoteStateProgress>, listState: String, query: SearchQuery, timezone: String,
): List<Note> {
    val selected = notes.toMutableList()
    for ((name, progress) in actions) {
        val action = progress.action
        val pin = action.pinned
        if (pin != null) {
            val index = selected.indexOfFirst { it.name == name }
            if (index >= 0) selected[index] = selected[index].copy(pinned = pin)
            continue
        }
        val previous = action.intent?.note
        val index = selected.indexOfFirst { it.name == name }
        val current = selected.getOrNull(index)
        val undoHome = action.intent?.undo == true && listState == "NORMAL"
        val candidate = when {
            undoHome -> (current ?: previous)?.copy(state = "NORMAL")
            action.intent?.undo == true -> null
            progress.unknown -> current ?: previous?.takeIf { it.state == listState }
            else -> null
        }
        val hit = progress.hit?.takeIf { it.query == query }
        if (candidate == null) {
            if (index >= 0 && (action.intent?.undo == true || listState != action.visibleState)) selected.removeAt(index)
        } else if (index >= 0) {
            selected[index] = candidate
        } else if (!query.filtered || query.matchesScope(candidate, timezone) &&
            (hit != null || query.text.isBlank() || query.mode == "keyword" && query.matchesKeyword(candidate))) {
            selected.add(hit?.index?.coerceIn(0, selected.size) ?: selected.size, candidate)
        }
    }
    return selected
}

internal fun filteredTimelineEntries(notes: List<Note>, queued: List<DraftEntity>, displayKeys: Map<String, String>): List<TimelineEntry> {
    val byTarget = queued.distinctBy { it.noteName }.associateBy { it.noteName }
    return notes.map { note ->
        val key = displayKeys[note.name] ?: note.name
        byTarget[note.name]?.let { TimelineEntry.Local(it, key, note) } ?: TimelineEntry.Remote(note, key)
    }
}

/** 本机编辑替换同一资源的远端卡片；新建记录按保存时间并入时间线。 */
@OptIn(ExperimentalTime::class)
fun timelineEntries(notes: List<Note>, local: List<DraftEntity>, displayKeys: Map<String, String> = emptyMap()): List<TimelineEntry> {
    val replaced = local.mapNotNull { it.targetName }.toSet()
    val entries = local.map { TimelineEntry.Local(it, displayKeys[it.targetName] ?: it.targetName ?: "queued:${it.id}") } +
        notes.filter { it.name !in replaced }.map { TimelineEntry.Remote(it, displayKeys[it.name] ?: it.name) }
    fun order(entry: TimelineEntry): Pair<String, String> = when (entry) {
        is TimelineEntry.Remote -> entry.note.createTime to entry.note.name
        is TimelineEntry.Local -> {
            val baseline = entry.draft.baselineJson?.let {
                runCatching { CoreJson.decodeFromString<Note>(it) }.getOrNull()
            }
            val time = baseline?.createTime?.takeIf { it.isNotBlank() } ?: entry.draft.createdAt.takeIf { it > 0 }
                ?.let { Instant.fromEpochMilliseconds(it).toString() }.orEmpty()
            time to (entry.draft.targetName ?: entry.key)
        }
    }
    return entries.distinctBy { it.key }.map { it to order(it) }.sortedWith { left, right ->
        compareNoteOrder(left.second.first, left.second.second, right.second.first, right.second.second)
    }.map { it.first }
}
