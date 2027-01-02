package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.CoreClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SettingsList<T>(private val read: suspend () -> T) {
    private val lock = Mutex()
    private val mutable = MutableStateFlow<T?>(null)
    val state = mutable.asStateFlow()
    @Volatile private var reads = 0L

    suspend fun refresh() {
        val before = reads
        lock.withLock {
            if (reads == before) load()
        }
    }

    suspend fun change(action: suspend (T?) -> T?) = lock.withLock {
        mutable.value = action(mutable.value)
        load()
    }

    private suspend fun load() {
        mutable.value = read()
        reads++
    }
}

internal class SettingsLists(val client: CoreClient) {
    val tokens = SettingsList { client.aiTokens().filter { it.revokedAt == null } }
    val revisions = SettingsList { client.aiRevisions() }
    val trash = SettingsList(client::trash)

    suspend fun prewarm() = refresh(listOf(tokens, revisions, trash))

    suspend fun prewarmAI() = refresh(listOf(tokens, revisions))

    suspend fun prewarmData() = refresh(listOf(trash))

    suspend fun refreshNotes() = refresh(listOf(revisions, trash))


    private suspend fun refresh(lists: List<SettingsList<*>>) = coroutineScope {
        lists.forEach { list ->
            launch {
                try { list.refresh() }
                catch (error: Exception) { if (error is CancellationException) throw error }
            }
        }
    }
}
