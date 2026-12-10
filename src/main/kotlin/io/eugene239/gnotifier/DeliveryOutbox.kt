package io.eugene239.gnotifier

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest

@Serializable
enum class DeliveryState { PENDING, SENT, REJECTED, FAILED }

@Serializable
data class DeliveryStatus(val id: String, val state: DeliveryState, val attempts: Int)

@Serializable
internal data class Delivery(
    val id: String,
    val fingerprint: String,
    val message: String,
    val threadId: Int?,
    val state: DeliveryState = DeliveryState.PENDING,
    val attempts: Int = 0,
    val nextAttempt: Long = 0,
    val updatedAt: Long,
) {
    fun status() = DeliveryStatus(id, state, attempts)
}

/** A bounded disk outbox for one chat and one process. Terminal records expire after 24 hours. */
class DeliveryOutbox(
    private val root: Path,
    private val chatId: String,
    private val capacity: Int = 1000,
    private val now: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val mutex = Mutex()
    private val dispatch = Mutex()
    private val dirty = mutableSetOf<String>()
    private val entries = mutableMapOf<String, Delivery>()
    private val channel: FileChannel
    private val lock: FileLock
    private var cooldownUntil = 0L

    init {
        Files.createDirectories(root)
        channel = FileChannel.open(root.resolve("outbox.lock"), CREATE, WRITE)
        try {
            lock = channel.tryLock() ?: error("Another process owns this outbox")
            val chatFile = root.resolve("chat.json")
            if (Files.exists(chatFile)) {
                require(Json.decodeFromString<String>(Files.readString(chatFile)) == chatId) {
                    "Outbox belongs to a different TELEGRAM_CHAT_ID"
                }
            } else atomicWrite(chatFile, Json.encodeToString(chatId))
            val cooldownFile = root.resolve("retry-until.json")
            if (Files.exists(cooldownFile)) cooldownUntil = Json.decodeFromString<Long>(Files.readString(cooldownFile))
            Files.list(root).use { files ->
                files.filter { it.fileName.toString().endsWith(".delivery.json") }.forEach { path ->
                    val entry = Json.decodeFromString<Delivery>(Files.readString(path))
                    require(validId(entry.id) && path == pathFor(entry.id) && entry.attempts >= 0) { "Invalid outbox entry" }
                    require(entries.put(entry.id, entry) == null) { "Duplicate outbox entry" }
                }
            }
        } catch (e: Exception) {
            channel.close() // Also releases an acquired lock on startup failure.
            throw e
        }
    }

    suspend fun enqueue(id: String, fingerprint: String, message: String, threadId: Int?): DeliveryStatus = mutex.withLock {
        flush()
        cleanup()
        entries[id]?.let {
            if (it.fingerprint != fingerprint) throw IdempotencyConflictException()
            return@withLock it.status()
        }
        if (entries.size >= capacity) throw OutboxFullException()
        val entry = Delivery(id, fingerprint, message, threadId, updatedAt = now())
        save(entry)
        entry.status()
    }

    suspend fun ensureCapacity() = mutex.withLock {
        flush()
        cleanup()
        if (entries.size >= capacity) throw OutboxFullException()
    }

    suspend fun status(id: String): DeliveryStatus? = mutex.withLock { flush(); entries[id]?.status() }

    suspend fun existing(id: String, fingerprint: String): DeliveryStatus? = mutex.withLock {
        flush()
        cleanup()
        entries[id]?.also {
            if (it.fingerprint != fingerprint) throw IdempotencyConflictException()
        }?.status()
    }

    suspend fun due(): List<String> = mutex.withLock {
        flush()
        if (cooldownUntil > now()) return@withLock emptyList()
        entries.values.filter { it.state == DeliveryState.PENDING && it.nextAttempt <= now() }
            .sortedBy { it.updatedAt }.take(20).map { it.id }
    }

    /** Network dispatch never overlaps, including HTTP handlers and the retry worker. */
    suspend fun deliver(id: String, send: suspend (String, Int?) -> SendResult): DeliveryStatus? {
        if (!dispatch.tryLock()) return status(id)
        try {
            val entry = mutex.withLock {
                entries[id]?.takeIf { it.state == DeliveryState.PENDING && it.nextAttempt <= now() && cooldownUntil <= now() }
            } ?: return status(id)
            if (entry.attempts >= 8) {
                return mutex.withLock {
                    val failed = entry.copy(state = DeliveryState.FAILED, message = "", updatedAt = now())
                    save(failed)
                    failed.status()
                }
            }
            // Persist attempt count first. A crash during the request leaves a recoverable pending entry.
            val attempt = entry.copy(attempts = entry.attempts + 1, updatedAt = now())
            mutex.withLock { save(attempt) }
            val result = send(attempt.message, attempt.threadId)
            return mutex.withLock {
                val state = when (result) {
                    SendResult.Success -> DeliveryState.SENT
                    SendResult.BadRequest -> DeliveryState.REJECTED
                    SendResult.TelegramError -> DeliveryState.FAILED
                    is SendResult.Retry -> if (attempt.attempts >= 8) DeliveryState.FAILED else DeliveryState.PENDING
                }
                val retryMs = if (result is SendResult.Retry) {
                    maxOf(result.afterSeconds * 1000, (1000L shl (attempt.attempts - 1).coerceIn(0, 8)))
                } else 0L
                if (result is SendResult.Retry && result.rateLimited) {
                    cooldownUntil = now() + retryMs
                    withContext(Dispatchers.IO) { atomicWrite(root.resolve("retry-until.json"), Json.encodeToString(cooldownUntil)) }
                }
                val updated = attempt.copy(state = state, nextAttempt = now() + retryMs, updatedAt = now(),
                    message = if (state == DeliveryState.PENDING) attempt.message else "")
                // Retain the result in memory if persistence fails, so a live process does not resend.
                entries[id] = updated
                dirty.add(id)
                save(updated)
                updated.status()
            }
        } finally {
            dispatch.unlock()
        }
    }

    private suspend fun save(entry: Delivery) = withContext(Dispatchers.IO) {
        atomicWrite(pathFor(entry.id), Json.encodeToString(entry))
        entries[entry.id] = entry
        dirty.remove(entry.id)
    }

    private suspend fun flush() {
        dirty.toList().forEach { save(entries.getValue(it)) }
    }

    private suspend fun cleanup() {
        val expired = entries.values.filter { it.state != DeliveryState.PENDING && now() - it.updatedAt >= 86_400_000 }
        withContext(Dispatchers.IO) { expired.forEach { Files.deleteIfExists(pathFor(it.id)) } }
        expired.forEach { entries.remove(it.id) }
    }

    private fun pathFor(id: String) = root.resolve("${digest(id)}.delivery.json")

    override fun close() {
        if (channel.isOpen) {
            lock.release()
            channel.close()
        }
    }

    companion object {
        fun validId(id: String) = id.length in 1..128 && id.all { it.isLetterOrDigit() && it.code < 128 || it in "._-" }
        fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
