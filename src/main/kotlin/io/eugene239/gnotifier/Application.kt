package io.eugene239.gnotifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

internal const val MAX_BODY_BYTES = 8192
private val appLogger = LoggerFactory.getLogger("io.eugene239.gnotifier")
private val requestJson = Json { ignoreUnknownKeys = true }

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
    val threadsFile = Path.of(config.telegramThreadsFile).toAbsolutePath()
    // Acquire the process lock before loading the topic directory.
    val outbox = DeliveryOutbox(threadsFile.parent.resolve("outbox"), config.telegramChatId, config.maxDeliveries)
    monitor.subscribe(ApplicationStopped) { outbox.close() }
    val topics = try {
        TopicDirectory(config.telegramChatId, threadsFile, config.telegramThreads,
            config.autoCreateTopics, config.maxTopics, config.topicCreationsPerMinute)
    } catch (e: Exception) {
        outbox.close()
        throw e
    }
    val requests = RateLimiter(config.requestsPerMinute)
    val admission = Mutex()
    install(ContentNegotiation) { json() }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            when (cause) {
                is CancellationException -> throw cause
                is IdempotencyConflictException -> call.respondText("Idempotency key already used with a different payload", status = HttpStatusCode.Conflict)
                is OutboxFullException -> call.respondText("Outbox capacity reached", status = HttpStatusCode.ServiceUnavailable)
                is IOException -> {
                    appLogger.error("Persistent storage unavailable")
                    call.respondText("Persistent storage unavailable", status = HttpStatusCode.ServiceUnavailable)
                }
                else -> {
                    // Exception text can include credentials or notification content.
                    appLogger.error("Unhandled failure: {}", cause.javaClass.simpleName)
                    call.respond(HttpStatusCode.InternalServerError)
                }
            }
        }
    }
    monitor.subscribe(ApplicationStarted) {
        launch {
            TelegramNotifier.send(httpClient, config, "Gnotifier Started")
            while (isActive) {
                try {
                    for (id in outbox.due()) {
                        outbox.deliver(id) { text, thread -> TelegramNotifier.send(httpClient, config, text, thread) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    appLogger.error("Outbox retry paused: persistent storage unavailable")
                }
                delay(1000)
            }
        }
    }
    routing {
        get("/health") {
            call.respond(HealthResponse("ok", ManagementFactory.getRuntimeMXBean().uptime, BuildInfo.version))
        }
        get("/threads") {
            if (!call.authorize(config, requests)) return@get
            call.respond(topics.list())
        }
        get("/deliveries/{id}") {
            if (!call.authorize(config, requests)) return@get
            val id = call.parameters["id"] ?: ""
            if (!DeliveryOutbox.validId(id)) {
                call.respond(HttpStatusCode.BadRequest)
                return@get
            }
            val status = outbox.status(id)
            if (status == null) call.respond(HttpStatusCode.NotFound) else call.respond(status)
        }
        post("/notify") {
            if (!call.authorize(config, requests)) return@post
            val ct = call.request.contentType()
            if (!ct.match(ContentType.Application.Json) && !ct.match(ContentType.Text.Plain) &&
                !ct.match(ContentType.Application.FormUrlEncoded)) {
                call.respond(HttpStatusCode.UnsupportedMediaType)
                return@post
            }
            val len = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (len != null && len > MAX_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge)
                return@post
            }
            // Bound actual bytes read even for chunked bodies and ignored JSON/form fields.
            val channel = call.receiveChannel()
            val bytes = channel.readRemaining(MAX_BODY_BYTES.toLong() + 1).readByteArray()
            if (bytes.size > MAX_BODY_BYTES) {
                channel.cancel(null)
                call.respond(HttpStatusCode.PayloadTooLarge)
                return@post
            }
            val payload = try {
                val body = bytes.decodeToString(throwOnInvalidSequence = true)
                when {
                    ct.match(ContentType.Application.Json) -> requestJson.decodeFromString<NotifyRequest>(body)
                    ct.match(ContentType.Text.Plain) -> NotifyRequest(body)
                    else -> {
                        val form = parseQueryString(body)
                        val id = form["threadId"]
                        require(id == null || id.toIntOrNull() != null)
                        NotifyRequest(requireNotNull(form["message"]), id?.toInt(), form["topic"])
                    }
                }
            } catch (_: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest)
                return@post
            } catch (_: java.nio.charset.CharacterCodingException) {
                call.respond(HttpStatusCode.BadRequest)
                return@post
            }
            val text = payload.message
            if (text.isEmpty() || text.codePointCount(0, text.length) > TelegramNotifier.TELEGRAM_MAX_MESSAGE ||
                payload.topic != null && (payload.threadId != null || !TopicDirectory.validName(payload.topic))) {
                call.respond(HttpStatusCode.BadRequest)
                return@post
            }
            val id = call.request.headers["Idempotency-Key"] ?: UUID.randomUUID().toString()
            if (!DeliveryOutbox.validId(id)) {
                call.respond(HttpStatusCode.BadRequest)
                return@post
            }
            val fingerprint = DeliveryOutbox.digest(requestJson.encodeToString(payload))
            call.response.header("Delivery-ID", id)
            call.response.header(HttpHeaders.Location, "/deliveries/$id")
            val enqueued = admission.withLock {
                val existing = outbox.existing(id, fingerprint)
                if (existing != null) return@withLock existing
                outbox.ensureCapacity()
                var threadId = payload.threadId
                if (threadId != null && topics.list().none { it.threadId == threadId }) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                if (payload.topic != null) {
                    threadId = try {
                        topics.resolve(payload.topic) { TelegramNotifier.createTopic(httpClient, config, it) }
                    } catch (e: TopicPolicyException) {
                        call.response.header(HttpHeaders.RetryAfter, "60")
                        call.respondText(if (e.disabled) "Automatic topic creation is disabled" else "Topic creation limit reached",
                            status = if (e.disabled) HttpStatusCode.Forbidden else HttpStatusCode.TooManyRequests)
                        return@post
                    } catch (_: TopicCreationException) {
                        call.respond(HttpStatusCode.BadGateway)
                        return@post
                    }
                }
                outbox.enqueue(id, fingerprint, text, threadId)
            }
            val status = if (enqueued.state == DeliveryState.PENDING)
                outbox.deliver(id) { message, thread -> TelegramNotifier.send(httpClient, config, message, thread) } else enqueued
            call.deliveryResponse(requireNotNull(status))
        }
    }
}

private suspend fun ApplicationCall.deliveryResponse(status: DeliveryStatus) {
    when (status.state) {
        DeliveryState.SENT -> respond(HttpStatusCode.NoContent)
        DeliveryState.PENDING -> respond(HttpStatusCode.Accepted, status)
        DeliveryState.REJECTED -> respond(HttpStatusCode.BadRequest, status)
        DeliveryState.FAILED -> respond(HttpStatusCode.BadGateway, status)
    }
}

private suspend fun ApplicationCall.authorize(config: Config, limiter: RateLimiter): Boolean {
    val header = request.headers[HttpHeaders.Authorization]
    val token = header?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")?.trim()
    if (token == null || !MessageDigest.isEqual(token.toByteArray(), config.notifyBearerToken.toByteArray())) {
        respond(HttpStatusCode.Unauthorized)
        return false
    }
    if (!limiter.allow()) {
        response.header(HttpHeaders.RetryAfter, "60")
        respond(HttpStatusCode.TooManyRequests)
        return false
    }
    return true
}
