package io.eugene239.gnotifier

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class DeliveryOutboxTest {
    @Test fun `pending delivery survives restart and completed key prevents resending`() = runBlocking<Unit> {
        val root = Files.createTempDirectory("outbox")
        DeliveryOutbox(root, "chat").use { it.enqueue("deploy-1", "hash", "hello", 42) }
        DeliveryOutbox(root, "chat").use { box ->
            assertEquals(listOf("deploy-1"), box.due())
            assertEquals(DeliveryState.SENT, box.deliver("deploy-1") { text, thread ->
                assertEquals("hello", text); assertEquals(42, thread); SendResult.Success
            }!!.state)
        }
        DeliveryOutbox(root, "chat").use { box ->
            assertEquals(DeliveryState.SENT, box.existing("deploy-1", "hash")!!.state)
            assertEquals(DeliveryState.SENT, box.deliver("deploy-1") { _, _ -> error("duplicate send") }!!.state)
            assertFailsWith<IdempotencyConflictException> { box.enqueue("deploy-1", "other", "different", null) }
        }
    }

    @Test fun `concurrent retries of the same key send once`() = runBlocking<Unit> {
        DeliveryOutbox(Files.createTempDirectory("outbox"), "chat").use { box ->
            box.enqueue("id", "hash", "hello", null)
            var sends = 0
            (1..20).map { async { box.deliver("id") { _, _ -> delay(10); sends++; SendResult.Success } } }.awaitAll()
            assertEquals(1, sends)
        }
    }

    @Test fun `rate limit respects retry_after and backoff before exhausting retries`() = runBlocking<Unit> {
        var time = 0L
        val root = Files.createTempDirectory("outbox")
        DeliveryOutbox(root, "chat", now = { time }).use { box ->
            box.enqueue("id", "hash", "hello", null)
            box.deliver("id") { _, _ -> SendResult.Retry(30, true) }
            time = 29_999
            assertTrue(box.due().isEmpty())
        }
        DeliveryOutbox(root, "chat", now = { time }).use { box ->
            assertTrue(box.due().isEmpty())
            time = 30_000
            assertEquals(listOf("id"), box.due())
            repeat(7) {
                box.deliver("id") { _, _ -> SendResult.Retry() }
                time += 300_000
            }
            assertEquals(DeliveryState.FAILED, box.status("id")!!.state)
            assertEquals(8, box.status("id")!!.attempts)
            assertTrue(box.due().isEmpty())
        }
    }

    @Test fun `capacity expires terminal keys after a day but never drops pending jobs`() = runBlocking<Unit> {
        var time = 0L
        DeliveryOutbox(Files.createTempDirectory("outbox"), "chat", 1, now = { time }).use { box ->
            box.enqueue("one", "h", "first", null)
            time = 86_400_000
            assertFailsWith<OutboxFullException> { box.enqueue("two", "h", "second", null) }
            box.deliver("one") { _, _ -> SendResult.Success }
            assertFailsWith<OutboxFullException> { box.enqueue("two", "h", "second", null) }
            time += 86_400_000
            box.enqueue("two", "h", "second", null)
            assertNull(box.status("one"))
        }
    }

    @Test fun `storage failure after successful send does not resend in live process`() = runBlocking<Unit> {
        val parent = Files.createTempDirectory("outbox")
        val root = parent.resolve("data")
        val moved = parent.resolve("moved")
        DeliveryOutbox(root, "chat").use { box ->
            box.enqueue("id", "h", "hello", null)
            assertFailsWith<java.io.IOException> {
                box.deliver("id") { _, _ ->
                    Files.move(root, moved)
                    Files.writeString(root, "block saving")
                    SendResult.Success
                }
            }
            Files.delete(root)
            Files.move(moved, root)
            assertEquals(DeliveryState.SENT, box.deliver("id") { _, _ -> error("must not resend") }!!.state)
        }
        DeliveryOutbox(root, "chat").use { assertEquals(DeliveryState.SENT, it.status("id")!!.state) }
    }

    @Test fun `single owner chat binding and corrupt state fail closed`() = runBlocking<Unit> {
        val root = Files.createTempDirectory("outbox")
        DeliveryOutbox(root, "chat").use {
            assertFails { DeliveryOutbox(root, "chat") }
            it.enqueue("id", "h", "hello", null)
        }
        assertFailsWith<IllegalArgumentException> { DeliveryOutbox(root, "other") }
        val path = root.resolve("${DeliveryOutbox.digest("id")}.delivery.json")
        Files.writeString(path, "broken")
        assertFails { DeliveryOutbox(root, "chat") }
        assertEquals("broken", Files.readString(path))
    }
}
