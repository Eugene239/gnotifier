package io.eugene239.gnotifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class TelegramNotifierTest {
    private val config = Config("secret", "chat", emptyList(), "bearer", 8080)

    @Test fun `Telegram retry_after is honored and permanent failures are not retried`() = runBlocking<Unit> {
        for ((code, body, expected) in listOf(
            Triple(HttpStatusCode.TooManyRequests, """{"ok":false,"parameters":{"retry_after":17}}""", SendResult.Retry(17, true)),
            Triple(HttpStatusCode.InternalServerError, "not json", SendResult.Retry()),
            Triple(HttpStatusCode.BadRequest, """{"ok":false,"error_code":400}""", SendResult.BadRequest),
            Triple(HttpStatusCode.Forbidden, """{"ok":false,"error_code":403}""", SendResult.TelegramError),
        )) {
            HttpClient(MockEngine { respond(body, code) }).use {
                assertEquals(expected, TelegramNotifier.send(it, config, "hello"))
            }
        }
    }

    @Test fun `emoji at message boundary is sent intact and oversized message never sends`() = runBlocking<Unit> {
        var sends = 0
        val text = "a".repeat(4095) + "🚀"
        HttpClient(MockEngine { request ->
            sends++
            val form = parseQueryString((request.body as TextContent).text)
            assertEquals(text, form["text"])
            respond("""{"ok":true}""")
        }).use {
            assertEquals(SendResult.Success, TelegramNotifier.send(it, config, text))
            assertEquals(SendResult.BadRequest, TelegramNotifier.send(it, config, text + "x"))
        }
        assertEquals(1, sends)
    }

    @Test fun `network failures are retryable and cancellation propagates`() = runBlocking<Unit> {
        HttpClient(MockEngine { throw java.io.IOException("network failure") }).use {
            assertEquals(SendResult.Retry(), TelegramNotifier.send(it, config, "hello"))
        }
        HttpClient(MockEngine { throw CancellationException("stop") }).use {
            assertFailsWith<CancellationException> { TelegramNotifier.send(it, config, "hello") }
        }
    }
}
