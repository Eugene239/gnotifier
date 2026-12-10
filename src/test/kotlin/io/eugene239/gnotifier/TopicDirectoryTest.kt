package io.eugene239.gnotifier

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class TopicDirectoryTest {
    @Test fun `create once under concurrency and reload on restart`() = runBlocking<Unit> {
        val file = Files.createTempDirectory("topics").resolve("threads.json")
        val directory = TopicDirectory("-1001", file)
        var creates = 0
        val ids = (1..20).map {
            async { directory.resolve("Releases 🚀") { delay(10); creates++; 42 } }
        }.awaitAll()
        assertEquals(List(20) { 42 }, ids)
        assertEquals(1, creates)
        val restarted = TopicDirectory("-1001", file)
        assertEquals(42, restarted.resolve("Releases 🚀") { error("must not create") })
        assertEquals(listOf(TelegramThread(42, "Releases 🚀")), restarted.list())
    }

    @Test fun `seed imports survive restart and conflicting or corrupt state fails closed`() = runBlocking<Unit> {
        val file = Files.createTempDirectory("topics").resolve("threads.json")
        TopicDirectory("chat", file, listOf(TelegramThread(7, "Deploy")))
        assertEquals(7, TopicDirectory("chat", file).resolve("Deploy") { error("create") })
        assertFailsWith<IllegalArgumentException> { TopicDirectory("other", file) }
        assertFailsWith<IllegalArgumentException> {
            TopicDirectory("chat", file, listOf(TelegramThread(8, "Deploy")))
        }
        Files.writeString(file, "broken")
        assertFails { TopicDirectory("chat", file) }
        assertEquals("broken", Files.readString(file))
    }

    @Test fun `validation and creation failure do not register a topic`() = runBlocking<Unit> {
        val file = Files.createTempDirectory("topics").resolve("threads.json")
        val directory = TopicDirectory("chat", file)
        for (name in listOf("", "  ", " Deploy", "x".repeat(129))) {
            assertFailsWith<IllegalArgumentException> { directory.resolve(name) { error("create") } }
        }
        assertFailsWith<TopicCreationException> { directory.resolve("Deploy") { throw TopicCreationException() } }
        assertTrue(directory.list().isEmpty())
        assertTrue(TopicDirectory("chat", file).list().isEmpty())
    }

    @Test fun `failed save keeps ID in memory and retries without duplicate creation`() = runBlocking<Unit> {
        val root = Files.createTempDirectory("topics")
        val file = root.resolve("threads.json")
        val directory = TopicDirectory("chat", file)
        Files.delete(file)
        Files.delete(root)
        Files.writeString(root, "block parent directory")
        assertFailsWith<java.io.IOException> { directory.resolve("Deploy") { 99 } }
        Files.delete(root)
        assertEquals(99, directory.resolve("Deploy") { error("must not create twice") })
        assertEquals(99, TopicDirectory("chat", file).resolve("Deploy") { error("must reload") })
    }
    @Test fun `topic policy limits only creation and persists the total quota`() = runBlocking<Unit> {
        var time = 0L
        val file = Files.createTempDirectory("topic-policy").resolve("threads.json")
        val directory = TopicDirectory("chat", file, maxTopics = 2, creationsPerMinute = 1, now = { time })
        assertEquals(1, directory.resolve("One") { 1 })
        assertEquals(1, directory.resolve("One") { error("existing") })
        assertFailsWith<TopicPolicyException> { directory.resolve("Two") { 2 } }
        time = 60_000
        assertEquals(2, directory.resolve("Two") { 2 })
        val restarted = TopicDirectory("chat", file, maxTopics = 2)
        assertFailsWith<TopicPolicyException> { restarted.resolve("Three") { 3 } }
        val disabled = TopicDirectory("chat", file, autoCreate = false)
        assertEquals(1, disabled.resolve("One") { error("existing") })
        assertTrue(assertFailsWith<TopicPolicyException> { disabled.resolve("Unknown") { 3 } }.disabled)
    }

}
