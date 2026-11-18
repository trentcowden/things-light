package com.trentcowden.things.api

/** A failure worth showing, already phrased for the user. */
open class RelayException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Things Cloud is limiting how fast requests come in (429). Changes stay queued and go next sync. */
class SlowDownException : RelayException("Things Cloud asked to slow down; changes will go shortly.")

/** No connection (no signal, DNS, timeout). Expected; retried later. */
class OfflineException(cause: Throwable) : RelayException("Offline", cause)

/** Things Cloud didn't accept the email and password. */
class UnauthorizedException : RelayException("Things Cloud didn't accept your email or password. Check Settings.")

/** No Things account set yet. */
class NotConfiguredException : RelayException("Sign in to Things Cloud in Settings.")

/** A change Things can't take (e.g. its to-do was deleted elsewhere). Retrying won't help. */
class RejectedException(message: String) : RelayException(message)

/** Result of undoing a sent op. */
sealed interface UndoResult {
    data object Deleted : UndoResult

    /** It already happened in Things: send the opposite op instead. */
    data class AlreadySettled(val status: String) : UndoResult

    /** Never arrived. */
    data object NotFound : UndoResult
}

/** Where changes go and the account's state comes from ([com.trentcowden.things.cloud.CloudRelay]; a fake in tests). */
interface Relay {
    suspend fun state(): RelayState

    /** Makes the change in Things. Sending the same op again doesn't repeat it. */
    suspend fun post(op: OpRequest): RemoteOp

    suspend fun undo(id: String): UndoResult
}
