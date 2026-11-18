package com.trentcowden.things.sync

import com.trentcowden.things.model.Change
import com.trentcowden.things.model.Snapshot

/** Where the account lives: Things Cloud ([com.trentcowden.things.cloud.ThingsCloud]); a fake in tests. */
interface Backend {
    /** The account as it is now. */
    suspend fun snapshot(): Snapshot

    /**
     * Makes [change] in Things; it's there once this returns. Sending the same [id] again
     * (after a reply was lost) is safe: it doesn't add anything twice.
     * Throws [com.trentcowden.things.model.RejectedException] if Things can't take it.
     */
    suspend fun send(id: String, change: Change)
}
