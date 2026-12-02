package io.github.fermin214.moerise.data

import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.presentation.decodeBough
import io.ktor.http.HttpMethod
import java.io.File
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class StarMapIntegrationTest {
    @Test
    fun readsAllNotesAndAppliesRebuildAndDeletionOnStandaloneCore() = runBlocking<Unit> {
        val file = File(requireNotNull(System.getenv("MOERISE_ANDROID_FIXTURE")))
        val fixture = CoreJson.parseToJsonElement(file.readText()).jsonObject
        fun field(name: String) = fixture.getValue(name).jsonPrimitive.content
        val core = CoreClient(field("origin"), SessionCookies(field("origin"), MemorySecrets()))
        try {
            core.login(field("username"), field("password"))
            suspend fun read() = decodeBough(core.api(HttpMethod.Get, "/map"))
            val initial = read()
            assertEquals("ready", initial.status)
            assertTrue(initial.points.isNotEmpty())
            val added = CoreJson.decodeFromString<Note>(core.api(HttpMethod.Post, "/notes",
                """{"content":"A new entry #bough"}""", UUID.randomUUID().toString()))
            val increment = read()
            assertEquals(initial.points.size + 1, increment.points.size)
            assertTrue(increment.points.any { it.name == added.name })
            assertNotEquals(initial.layoutVersion, increment.layoutVersion)
            core.api(HttpMethod.Delete, "/notes/${added.name.removePrefix("memos/")}",
                """{"source_hash":"${added.sourceHash}"}""", UUID.randomUUID().toString())
            val deleted = read()
            assertEquals(initial.points.map { it.name }.toSet(), deleted.points.map { it.name }.toSet())
            core.api(HttpMethod.Post, "/map/rebuild", "{}")
            assertNotEquals(deleted.layoutFrame, read().layoutFrame)
        } finally {
            core.close()
        }
    }
}
