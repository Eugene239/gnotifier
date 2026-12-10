package io.eugene239.gnotifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import java.util.Collections
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.*

class NotificationTest {
    @Test fun `API routes by name supports forms and legacy IDs and rejects ambiguous input`() = testApplication {
        val requests = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val telegram = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath.substringAfterLast('/')
            val body = (request.body as io.ktor.http.content.TextContent).text
            requests += path to body
            respond(if (path == "createForumTopic") """{"ok":true,"result":{"message_thread_id":42,"name":"Deploy"}}""" else """{"ok":true}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val config = Config("secret", "chat", emptyList(), "bearer", 8080,
            Files.createTempDirectory("api-topics").resolve("threads.json").toString())
        application { notificationModule(config, telegram) }
        suspend fun notify(body: String) = client.post("/notify") {
            bearerAuth("bearer")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.Unauthorized, client.post("/notify").status)
        assertEquals(HttpStatusCode.BadRequest, notify("""{"message":"x","topic":" "}""").status)
        assertEquals(HttpStatusCode.BadRequest, notify("""{"message":"x","topic":"Deploy","threadId":42}""").status)
        assertEquals(HttpStatusCode.NoContent, notify("""{"message":"one","topic":"Deploy"}""").status)
        assertEquals(HttpStatusCode.NoContent, client.post("/notify") {
            bearerAuth("bearer")
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("message=two&topic=Deploy")
        }.status)
        assertEquals(HttpStatusCode.NoContent, notify("""{"message":"three","threadId":42}""").status)
        assertEquals(HttpStatusCode.BadRequest, notify("""{"message":"x","threadId":99}""").status)
        assertEquals(1, requests.count { it.first == "createForumTopic" })
        assertEquals(3, requests.count { it.first == "sendMessage" && "message_thread_id=42" in it.second })
        val directory = client.get("/threads") { bearerAuth("bearer") }
        assertEquals(HttpStatusCode.OK, directory.status)
        assertEquals("""[{"threadId":42,"name":"Deploy"}]""", directory.bodyAsText())
        telegram.close()
    }

    @Test fun `Telegram permission failure is reported without fallback send`() = testApplication {
        var creates = 0
        val telegram = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("createForumTopic")) {
                creates++
                respond("""{"ok":false,"error_code":403}""", HttpStatusCode.Forbidden)
            } else respond("""{"ok":true}""") // startup message
        })
        application { notificationModule(Config("secret", "chat", emptyList(), "bearer", 8080,
            Files.createTempDirectory("api-topics").resolve("threads.json").toString()), telegram) }
        val response = client.post("/notify") {
            bearerAuth("bearer")
            contentType(ContentType.Application.Json)
            setBody("""{"message":"x","topic":"Deploy"}""")
        }
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals(1, creates)
        telegram.close()
    }
}
