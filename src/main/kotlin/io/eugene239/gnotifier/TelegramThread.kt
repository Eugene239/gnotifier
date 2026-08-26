package io.eugene239.gnotifier

import kotlinx.serialization.Serializable

@Serializable
data class TelegramThread(
    val threadId: Int,
    val name: String,
)
