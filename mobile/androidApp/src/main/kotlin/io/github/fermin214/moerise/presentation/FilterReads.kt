package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.NoteRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.collect

internal data class FilterPage(val tags: TagPage, val calendar: CalendarPage, val summary: CalendarSummary)

class FilterReads(
    private val repository: suspend () -> NoteRepository,
    private val account: () -> String?,
    private val timezone: () -> String,
    private val scope: CoroutineScope,
) {
    private data class ReadKey(val account: String, val timezone: String, val filter: String, val projection: Long)
    private val tags = linkedMapOf<ReadKey, TagPage>()
    private val calendars = linkedMapOf<ReadKey, CalendarPage>()
    private val summaries = linkedMapOf<ReadKey, CalendarSummary>()
    private var observedRepository: NoteRepository? = null
    private var observation: Job? = null
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()

    fun clear() {
        tags.clear()
        calendars.clear()
        summaries.clear()
        mutableRevision.value++
    }

    private fun key(filter: String) = account()?.let { ReadKey(it, timezone(), filter, observedRepository?.projection?.value ?: -1) }

    internal fun cachedTags(state: String): TagPage? = tags[key(state)]
    internal fun cachedCalendar(month: String): CalendarPage? = calendars[key(month)]
    internal fun cachedCalendarSummary(): CalendarSummary? = summaries[key("NORMAL")]
    internal fun cached(state: String, month: String): FilterPage? =
        cachedTags(state)?.let { tags -> cachedCalendar(month)?.let { calendar ->
            cachedCalendarSummary()?.let { FilterPage(tags, calendar, it) }
        } }

    internal suspend fun writingTags(owner: String): List<TagCount> {
        if (account() != owner) return emptyList()
        val result = observeRepository(owner).localWritingTags(owner)
        return if (account() == owner) result else emptyList()
    }

    internal suspend fun filters(state: String, month: String): FilterPage =
        FilterPage(tags(state), calendar(month), calendarSummary())

    internal suspend fun tags(state: String): TagPage =
        read(state, tags) { key -> localTagPage(key.account, state) }

    internal suspend fun calendar(month: String): CalendarPage =
        read(month, calendars) { key -> localCalendarPage(key.account, "NORMAL", month, key.timezone) }

    internal suspend fun calendarSummary(): CalendarSummary =
        read("NORMAL", summaries) { key -> localCalendarSummary(key.account, "NORMAL", key.timezone) }

    private suspend fun <T> read(filter: String, pages: MutableMap<ReadKey, T>, load: suspend NoteRepository.(ReadKey) -> T): T {
        val owner = account() ?: throw CancellationException()
        key(filter)?.let(pages::get)?.let { return it }
        val repo = observeRepository(owner)
        val key = key(filter) ?: throw CancellationException()
        pages[key]?.let { return it }
        val page = repo.load(key)
        if (key != key(filter)) throw CancellationException()
        if (pages.size >= 24) pages.remove(pages.keys.first())
        pages[key] = page
        return page
    }

    private suspend fun observeRepository(owner: String): NoteRepository {
        val repo = observedRepository ?: repository()
        if (account() != owner) throw CancellationException()
        if (observedRepository !== repo) {
            observation?.cancel()
            observedRepository = repo
            observation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                repo.projection.drop(1).collect {
                    tags.keys.removeAll { key -> key.projection != repo.projection.value }
                    calendars.keys.removeAll { key -> key.projection != repo.projection.value }
                    summaries.keys.removeAll { key -> key.projection != repo.projection.value }
                    mutableRevision.value++
                }
            }
        }
        return repo
    }
}
