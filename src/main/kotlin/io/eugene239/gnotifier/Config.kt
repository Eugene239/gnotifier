package io.eugene239.gnotifier

import kotlinx.serialization.json.Json

data class Config(
    val telegramBotToken: String,
    val telegramChatId: String,
    val telegramThreads: List<TelegramThread>,
    val notifyBearerToken: String,
    val port: Int,
    val telegramThreadsFile: String = "data/threads.json",
) {
    companion object {
        fun fromEnv(): Config {
            val token = env("TELEGRAM_BOT_TOKEN")
            val chatId = env("TELEGRAM_CHAT_ID")
            val threads = parseThreads(System.getenv("TELEGRAM_THREADS_JSON"))
            val bearer = env("NOTIFY_BEARER_TOKEN")
            val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
            require(port in 1..65535) { "PORT must be 1-65535" }
            return Config(
                telegramBotToken = token,
                telegramChatId = chatId,
                telegramThreads = threads,
                notifyBearerToken = bearer,
                port = port,
                telegramThreadsFile = System.getenv("TELEGRAM_THREADS_FILE")?.also {
                    require(it.isNotBlank()) { "TELEGRAM_THREADS_FILE must not be blank" }
                } ?: "data/threads.json",
            )
        }

        private fun env(name: String): String =
            System.getenv(name)?.takeIf { it.isNotBlank() }
                ?: error("Missing or empty required environment variable: $name")

        private fun parseThreads(value: String?): List<TelegramThread> {
            if (value.isNullOrBlank()) return emptyList()
            val threads = try {
                Json.decodeFromString<List<TelegramThread>>(value)
            } catch (e: Exception) {
                throw IllegalArgumentException("TELEGRAM_THREADS_JSON must be a JSON array of {threadId, name}", e)
            }
            require(threads.all { it.threadId > 0 && it.name.isNotBlank() }) {
                "TELEGRAM_THREADS_JSON entries require a positive threadId and non-blank name"
            }
            require(threads.map { it.threadId }.distinct().size == threads.size) {
                "TELEGRAM_THREADS_JSON must not contain duplicate threadId values"
            }
            return threads.sortedBy { it.threadId }
        }
    }
}
