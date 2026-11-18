package com.trentcowden.things.storage

import com.trentcowden.things.model.Change
import kotlinx.serialization.Serializable

/**
 * A change made on the phone, in the queue from the moment it's made until a fetch after
 * it was sent (which then shows it), or, if Things refused it, until it's dismissed.
 */
@Serializable
data class LocalOp(
    /** Chosen here; sending it again with the same id is safe (see Backend.send). */
    val id: String,
    /** Wall-clock millis when made on the phone. */
    val createdAt: Long,
    val change: Change,
    /** A send was started, so it may be in Things even if no reply came. Undo then sends the opposite. */
    val attempted: Boolean = false,
    /** Millis when Things took it; null until then. */
    val sentAt: Long? = null,
    /** Why Things refused it; it's never sent again (shown under Problems until dismissed). */
    val error: String? = null,
) {
    val sent: Boolean get() = sentAt != null
    val failed: Boolean get() = error != null
}

@Serializable
data class LocalQueue(val ops: List<LocalOp> = emptyList()) {
    companion object {
        /** 2: one [Change] per op. */
        const val VERSION = 2
    }
}
