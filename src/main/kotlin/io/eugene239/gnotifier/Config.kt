package io.eugene239.gnotifier

import kotlinx.serialization.json.Json

data class Config(
    val telegramBotToken: String,
    val telegramChatId: String,
    val telegramThreads: List<TelegramThread>,
    val notifyBearerToken: String,
    val port: Int,
    val telegramThreadsFile: String = "data/threads.json",
    val autoCreateTopics: Boolean = true,
    val maxTopics: Int = 100,
    val topicCreationsPerMinute: Int = 5,
    val requestsPerMinute: Int = 60,
    val maxDeliveries: Int = 1000,
) {
    companion object {
        fun fromEnv(): Config {
            val token = env("TELEGRAM_BOT_TOKEN")
            val chatId = env("TELEGRAM_CHAT_ID")
            val threads = parseThreads(System.getenv("TELEGRAM_THREADS_JSON"))
            val bearer = env("NOTIFY_BEARER_TOKEN")
            val port = System.getenv("PORT")?.let { requireNotNull(it.toIntOrNull()) { "PORT must be an integer" } } ?: 8080
            require(port in 1..65535) { "PORT must be 1-65535" }
            return Config(
                telegramBotToken = token,
                telegramChatId = chatId,
                telegramThreads = threads,
                notifyBearerToken = bearer,
                port = port,
                autoCreateTopics = System.getenv("TELEGRAM_AUTO_CREATE_TOPICS")?.let {
                    requireNotNull(it.toBooleanStrictOrNull()) { "TELEGRAM_AUTO_CREATE_TOPICS must be true or false" }
                } ?: true,
                maxTopics = positiveInt("TELEGRAM_MAX_TOPICS", 100),
                topicCreationsPerMinute = positiveInt("TELEGRAM_TOPIC_CREATIONS_PER_MINUTE", 5),
                requestsPerMinute = positiveInt("NOTIFY_REQUESTS_PER_MINUTE", 60),
                maxDeliveries = positiveInt("NOTIFY_MAX_DELIVERIES", 1000),
                telegramThreadsFile = System.getenv("TELEGRAM_THREADS_FILE")?.also {
                    require(it.isNotBlank()) { "TELEGRAM_THREADS_FILE must not be blank" }
                } ?: "data/threads.json",
            )
        }

        private fun positiveInt(name: String, default: Int): Int = System.getenv(name)?.let {
            requireNotNull(it.toIntOrNull()?.takeIf { number -> number in 1..100_000 }) { "$name must be 1-100000" }
        } ?: default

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
