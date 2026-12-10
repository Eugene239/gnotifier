package io.eugene239.gnotifier

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/** One process owns this directory. Persist before sending; never silently reset corrupt state. */
class TopicDirectory(
    private val chatId: String,
    private val file: Path,
    seeds: List<TelegramThread> = emptyList(),
    private val autoCreate: Boolean = true,
    private val maxTopics: Int = 100,
    creationsPerMinute: Int = 5,
    now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val mutex = Mutex()
    private val creationLimiter = RateLimiter(creationsPerMinute, now)
    private val json = Json { prettyPrint = true }
    private var dirty = false
    private val threads: MutableMap<String, TelegramThread>

    init {
        val saved = if (Files.exists(file)) {
            json.decodeFromString<SavedTopics>(Files.readString(file)).also {
                require(it.chatId == chatId) { "Topic directory belongs to a different TELEGRAM_CHAT_ID" }
            }.threads
        } else emptyList()
        validate(saved)
        validate(seeds)
        threads = saved.associateBy { it.name }.toMutableMap()
        for (seed in seeds) {
            require(threads[seed.name]?.let { it == seed } != false) { "Conflicting topic name in seed directory" }
            require(threads.values.none { it.threadId == seed.threadId && it.name != seed.name }) {
                "Conflicting topic ID in seed directory"
            }
            threads[seed.name] = seed
        }
        persist() // Fail startup if storage is unwritable; save initial imports as well.
    }

    suspend fun list(): List<TelegramThread> = mutex.withLock { threads.values.sortedBy { it.threadId } }

    suspend fun resolve(name: String, create: suspend (String) -> Int): Int {
        require(validName(name)) { "topic must contain 1-128 characters, without surrounding whitespace" }
        return mutex.withLock {
            if (name !in threads) {
                if (!autoCreate) throw TopicPolicyException(disabled = true)
                if (threads.size >= maxTopics || !creationLimiter.allow()) throw TopicPolicyException()
            }
            val thread = threads[name] ?: TelegramThread(create(name), name).also {
                require(it.threadId > 0) { "Telegram returned an invalid topic ID" }
                threads[name] = it
                dirty = true
            }
            // Keep the new ID in memory even if saving fails. Subsequent requests retry saving,
            // rather than creating a duplicate topic while this process is alive.
            if (dirty) {
                withContext(Dispatchers.IO) { persist() }
                dirty = false
            }
            thread.threadId
        }
    }

    private fun persist() {
        atomicWrite(file, json.encodeToString(SavedTopics(chatId, threads.values.sortedBy { it.threadId })))
    }

    private fun validate(values: List<TelegramThread>) {
        require(values.all { it.threadId > 0 && validName(it.name) }) { "Invalid topic directory entry" }
        require(values.map { it.name }.distinct().size == values.size) { "Duplicate topic names" }
        require(values.map { it.threadId }.distinct().size == values.size) { "Duplicate topic IDs" }
    }

    companion object {
        fun validName(name: String): Boolean = name.isNotBlank() && name == name.trim() &&
            name.codePointCount(0, name.length) in 1..128
    }
}

@Serializable
private data class SavedTopics(val chatId: String, val threads: List<TelegramThread>)
