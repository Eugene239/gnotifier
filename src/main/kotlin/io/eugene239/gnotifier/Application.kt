package io.eugene239.gnotifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import java.nio.file.Path
import java.io.IOException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.JsonConvertException
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentType
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory

internal const val MAX_BODY_BYTES = 8192

private val log = LoggerFactory.getLogger("io.eugene239.gnotifier")

fun main() {
    val config = Config.fromEnv()
    val httpClient = HttpClient(Java) {
        install(HttpTimeout) {
            requestTimeoutMillis = 15_000
            connectTimeoutMillis = 5_000
            socketTimeoutMillis = 15_000
        }
    }
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") {
        monitor.subscribe(ApplicationStopped) { httpClient.close() }
        notificationModule(config, httpClient)
    }.start(wait = true)
}

fun Application.notificationModule(config: Config, httpClient: HttpClient) {
    val topics = TopicDirectory(config.telegramChatId, Path.of(config.telegramThreadsFile), config.telegramThreads)
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                isLenient = false
                explicitNulls = false
            },
        )
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            call.application.log.error("Unhandled failure", cause)
            call.respond(HttpStatusCode.InternalServerError)
        }
    }
    monitor.subscribe(ApplicationStarted) {
        launch {
            when (TelegramNotifier.send(httpClient, config, "Gnotifier Started")) {
                SendResult.Success -> { }
                else -> log.warn("Startup Telegram notification failed")
            }
        }
    }
    routing {
        get("/health") {
            call.respond(
                HealthResponse(
                    status = "ok",
                    uptimeMs = ManagementFactory.getRuntimeMXBean().uptime,
                    version = BuildInfo.version,
                ),
            )
        }
        get("/threads") {
            if (!call.validateBearer(config)) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            }
            call.respond(topics.list())
        }
        post("/notify") {
            if (!call.validateBearer(config)) {
                call.respond(HttpStatusCode.Unauthorized)
                return@post
            }
            val ct = call.request.contentType()
            val len = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (len != null && len > MAX_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge)
                return@post
            }
            var threadId: Int? = null
            var topic: String? = null
            val text: String = when {
                ct.match(ContentType.Application.Json) -> {
                    val payload = try {
                        call.receive<NotifyRequest>()
                    } catch (e: BadRequestException) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@post
                    } catch (e: SerializationException) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@post
                    } catch (e: JsonConvertException) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@post
                    }
                    topic = payload.topic
                    threadId = payload.threadId
                    payload.message
                }
                ct.match(ContentType.Text.Plain) -> {
                    val body = call.receiveText()
                    if (body.length > MAX_BODY_BYTES) {
                        call.respond(HttpStatusCode.PayloadTooLarge)
                        return@post
                    }
                    body
                }
                ct.match(ContentType.Application.FormUrlEncoded) -> {
                    val parameters = call.receiveParameters()
                    val message = parameters["message"] ?: run {
                        call.respond(HttpStatusCode.BadRequest)
                        return@post
                    }
                    topic = parameters["topic"]
                    val rawThreadId = parameters["threadId"]
                    threadId = rawThreadId?.toIntOrNull()
                    if (rawThreadId != null && threadId == null) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@post
                    }
                    message
                }
                else -> {
                    call.respond(HttpStatusCode.UnsupportedMediaType)
                    return@post
                }
            }
            if (text.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest)
                return@post
            }
            if (text.length > MAX_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge)
                return@post
            }
            if (topic != null && (threadId != null || !TopicDirectory.validName(topic))) {
                call.respond(HttpStatusCode.BadRequest)
                return@post
            }
            if (threadId != null && topics.list().none { it.threadId == threadId }) {
                call.respond(HttpStatusCode.BadRequest)
                return@post
            }
            if (topic != null) {
                threadId = try {
                    topics.resolve(topic) { TelegramNotifier.createTopic(httpClient, config, it) }
                } catch (_: TopicCreationException) {
                    call.respond(HttpStatusCode.BadGateway)
                    return@post
                } catch (_: IOException) {
                    log.error("Failed to persist topic directory")
                    call.respond(HttpStatusCode.ServiceUnavailable)
                    return@post
                }
            }
            log.info("Incoming notify: messageLength={} threadId={}", text.length, threadId)
            when (TelegramNotifier.send(httpClient, config, text, threadId)) {
                SendResult.Success -> call.respond(HttpStatusCode.NoContent)
                SendResult.BadRequest -> call.respond(HttpStatusCode.BadRequest)
                SendResult.TelegramError -> call.respond(HttpStatusCode.BadGateway)
            }
        }
    }
}

private fun ApplicationCall.validateBearer(config: Config): Boolean {
    val header = request.headers[HttpHeaders.Authorization] ?: return false
    val prefix = "Bearer "
    if (!header.startsWith(prefix)) return false
    val token = header.removePrefix(prefix).trim()
    return token == config.notifyBearerToken
}
