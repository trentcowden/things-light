package com.trentcowden.things.model

/** A sync failure worth showing, already phrased for the user. */
open class SyncException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Things Cloud is limiting how fast requests come in (429). Changes stay queued and go next sync. */
class SlowDownException : SyncException("Things Cloud asked to slow down; changes will go shortly.")

/** No connection (no signal, DNS, timeout). Expected; retried later. */
class OfflineException(cause: Throwable) : SyncException("Offline", cause)

/** Things Cloud didn't accept the email and password. */
class UnauthorizedException : SyncException("Things Cloud didn't accept your email or password. Check Settings.")

/** No Things account set yet. */
class NotConfiguredException : SyncException("Sign in to Things Cloud in Settings.")

/** A change Things can't take (e.g. its to-do was deleted elsewhere). Retrying won't help. */
class RejectedException(message: String) : SyncException(message)
