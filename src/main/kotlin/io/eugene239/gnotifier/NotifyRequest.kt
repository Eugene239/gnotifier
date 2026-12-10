package io.eugene239.gnotifier

import kotlinx.serialization.Serializable

@Serializable
data class NotifyRequest(
    val message: String,
    val threadId: Int? = null,
    val topic: String? = null,
)
