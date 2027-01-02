package io.github.fermin214.moerise.markdown

import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class NoteSearchRankerTest {
    private data class FixtureNote(
        val name: String,
        val content: String,
        val tags: List<String>,
        val createTime: String,
    )

    @Test
    fun sharedDirectSearchRankingFixtureMatchesAcrossCases() {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("search-ranking.json"))
        val root = Json.parseToJsonElement(stream.bufferedReader().readText()).jsonObject
        val cases = root.getValue("cases").jsonArray
        for (caseEl in cases) {
            val obj = caseEl.jsonObject
            val caseName = obj.getValue("name").jsonPrimitive.content
            val rawQuery = obj.getValue("query").jsonPrimitive.content
            val notes = obj.getValue("notes").jsonArray.map { noteEl ->
                val n = noteEl.jsonObject
                FixtureNote(
                    name = n.getValue("name").jsonPrimitive.content,
                    content = n.getValue("content").jsonPrimitive.content,
                    tags = n["tags"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    createTime = n.getValue("create_time").jsonPrimitive.content,
                )
            }
            val expected = obj.getValue("expected").jsonArray.map { it.jsonPrimitive.content }
            val query = NoteSearchRanker.prepareQuery(rawQuery)
            val ranked = notes.mapNotNull { note ->
                val rank = NoteSearchRanker.score(query, note.content, note.tags) ?: return@mapNotNull null
                note to rank
            }.sortedWith { (aNote, aRank), (bNote, bRank) ->
                val keyCmp = NoteSearchRanker.compareKeys(aRank, bRank)
                if (keyCmp != 0) return@sortedWith keyCmp
                val aInst = runCatching { Instant.parse(aNote.createTime) }.getOrNull() ?: Instant.EPOCH
                val bInst = runCatching { Instant.parse(bNote.createTime) }.getOrNull() ?: Instant.EPOCH
                val timeCmp = bInst.compareTo(aInst)
                if (timeCmp != 0) timeCmp else bNote.name.compareTo(aNote.name)
            }.map { it.first.name }
            assertEquals("case=$caseName", expected, ranked)
        }
    }
}
