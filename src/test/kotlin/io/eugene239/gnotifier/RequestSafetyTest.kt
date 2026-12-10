package io.eugene239.gnotifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import java.nio.file.Files
import kotlin.test.*

class RequestSafetyTest {
    @Test fun `actual byte limit covers unknown-length JSON form text and multibyte bodies`() = testApplication {
        val telegram = HttpClient(MockEngine { respond("""{"ok":true}""") })
        application { notificationModule(config(), telegram) }
        val cases = listOf(
            ContentType.Application.Json to """{"message":"x","ignored":"${"x".repeat(9000)}"}""".toByteArray(),
            ContentType.Application.FormUrlEncoded to ("message=x&ignored=" + "x".repeat(9000)).toByteArray(),
            ContentType.Text.Plain to "x".repeat(9000).toByteArray(),
            ContentType.Text.Plain to "€".repeat(3000).toByteArray(),
        )
        for ((type, bytes) in cases) {
            val response = client.post("/notify") {
                bearerAuth("bearer")
                setBody(object : OutgoingContent.ReadChannelContent() {
                    override val contentType = type
                    override fun readFrom() = ByteReadChannel(bytes)
                })
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status, type.toString())
        }
        assertEquals(HttpStatusCode.BadRequest, client.post("/notify") {
            bearerAuth("bearer"); contentType(ContentType.Text.Plain); setBody("x".repeat(4097))
        }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/notify") {
            bearerAuth("bearer"); contentType(ContentType.Text.Plain); setBody(byteArrayOf(0xc3.toByte(), 0x28))
        }.status)
        telegram.close()
    }

    @Test fun `API key is durable status is visible and conflicting payload is rejected`() = testApplication {
        var sends = 0
        val telegram = HttpClient(MockEngine { request ->
            if ((request.body as io.ktor.http.content.TextContent).text.contains("text=hello")) sends++
            respond("""{"ok":true}""")
        })
        application { notificationModule(config(), telegram) }
        suspend fun notify(text: String) = client.post("/notify") {
            bearerAuth("bearer"); header("Idempotency-Key", "deploy-42")
            contentType(ContentType.Text.Plain); setBody(text)
        }
        assertEquals(HttpStatusCode.NoContent, notify("hello").status)
        assertEquals(HttpStatusCode.NoContent, notify("hello").status)
        assertEquals(1, sends)
        assertEquals(HttpStatusCode.Conflict, notify("changed").status)
        val status = client.get("/deliveries/deploy-42") { bearerAuth("bearer") }
        assertTrue(status.bodyAsText().contains("SENT"))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/deliveries/deploy-42").status)
        telegram.close()
    }

    @Test fun `rate limit uses bearer identity rather than spoofable forwarding header`() = testApplication {
        val telegram = HttpClient(MockEngine { respond("""{"ok":true}""") })
        application { notificationModule(config().copy(requestsPerMinute = 1), telegram) }
        assertEquals(HttpStatusCode.OK, client.get("/threads") { bearerAuth("bearer") }.status)
        assertEquals(HttpStatusCode.TooManyRequests, client.get("/threads") {
            bearerAuth("bearer"); header("X-Forwarded-For", "192.0.2.2")
        }.status)
        telegram.close()
    }

    private fun config() = Config("secret", "chat", emptyList(), "bearer", 8080,
        Files.createTempDirectory("safe-api").resolve("threads.json").toString())
}
