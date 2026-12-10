package io.eugene239.gnotifier

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import org.slf4j.LoggerFactory
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

sealed interface SendResult {
    data object Success : SendResult
    data object BadRequest : SendResult
    data object TelegramError : SendResult
    data class Retry(val afterSeconds: Long = 1, val rateLimited: Boolean = false) : SendResult
}

object TelegramNotifier {
    private val log = LoggerFactory.getLogger(TelegramNotifier::class.java)
    const val TELEGRAM_MAX_MESSAGE = 4096

    suspend fun send(
        client: HttpClient,
        config: Config,
        text: String,
        threadId: Int? = null,
    ): SendResult {
        if (text.isEmpty() || text.codePointCount(0, text.length) > TELEGRAM_MAX_MESSAGE) return SendResult.BadRequest
        val payload = text
        val url =
            "https://api.telegram.org/bot${config.telegramBotToken}/sendMessage"
        val body = buildFormBody(config.telegramChatId, payload, threadId)
        return try {
            val response = client.post(url) {
                header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
                setBody(body)
            }
            val raw = response.bodyAsText()
            val result = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
            if (response.status.value == 429 || response.status.value >= 500) {
                val seconds = result?.get("parameters")?.jsonObject?.get("retry_after")?.jsonPrimitive?.intOrNull
                    ?.toLong()?.coerceIn(1, 86400) ?: 1L
                return SendResult.Retry(seconds, rateLimited = response.status.value == 429)
            }
            if (result == null) return SendResult.TelegramError
            if (response.status != HttpStatusCode.OK || result["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                val code = result["error_code"]?.jsonPrimitive?.intOrNull
                log.warn("Telegram send rejected: status={} code={}", response.status.value, code)
                return if (code == 400) SendResult.BadRequest else SendResult.TelegramError
            }
            SendResult.Success
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Telegram send failed: {}", e.javaClass.simpleName)
            SendResult.Retry()
        }
    }

    suspend fun createTopic(client: HttpClient, config: Config, name: String): Int {
        try {
            val response = client.post("https://api.telegram.org/bot${config.telegramBotToken}/createForumTopic") {
                header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
                setBody("chat_id=${URLEncoder.encode(config.telegramChatId, StandardCharsets.UTF_8)}&name=${URLEncoder.encode(name, StandardCharsets.UTF_8)}")
            }
            val result = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            if (response.status != HttpStatusCode.OK || result["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                log.warn("Telegram topic creation rejected: status={}", response.status.value)
                throw TopicCreationException()
            }
            return result["result"]?.jsonObject?.get("message_thread_id")?.jsonPrimitive?.intOrNull
                ?.takeIf { it > 0 } ?: throw TopicCreationException()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never include client exceptions: request URLs contain the bot token.
            throw TopicCreationException()
        }
    }

    private fun buildFormBody(chatId: String, text: String, threadId: Int?): String {
        val enc = StandardCharsets.UTF_8.name()
        val fields = mutableListOf(
            "chat_id=${URLEncoder.encode(chatId, enc)}",
            "text=${URLEncoder.encode(text, enc)}",
        )
        if (threadId != null) {
            fields += "message_thread_id=$threadId"
        }
        return fields.joinToString("&")
    }
}

class TopicCreationException : RuntimeException("Telegram topic creation failed; check chat type and bot permissions")
