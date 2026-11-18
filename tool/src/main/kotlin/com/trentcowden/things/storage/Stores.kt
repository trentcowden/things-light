package com.trentcowden.things.storage

import com.trentcowden.things.model.Snapshot
import kotlinx.serialization.Serializable
import java.io.File

/** Where the sync engine keeps what must survive a restart. A fake in tests. */
interface SyncStore {
    fun loadQueue(): LocalQueue
    fun saveQueue(queue: LocalQueue)
    fun loadState(): CachedState?
    fun saveState(state: CachedState)
    fun clearState()
}

/** The account as last fetched, so the tool opens instantly and offline. */
@Serializable
data class CachedState(
    val snapshot: Snapshot,
    /** Millis when the fetch that produced it started. */
    val fetchedAt: Long,
)

/** [SyncStore] on versioned JSON files in the tool's private storage. */
class FileSyncStore(filesDir: File) : SyncStore {
    private val queueFile = VersionedJsonFile(File(filesDir, "queue.json"), LocalQueue.serializer(), LocalQueue.VERSION, LocalQueue::migrate)

    /** 2: just the snapshot (1 was the relay's reply). An older one is dropped; the next sync rebuilds it. */
    private val stateFile = VersionedJsonFile(File(filesDir, "state.json"), CachedState.serializer(), 2)

    override fun loadQueue() = queueFile.read() ?: LocalQueue()
    override fun saveQueue(queue: LocalQueue) {
        queueFile.write(queue)
    }

    override fun loadState() = stateFile.read()
    override fun saveState(state: CachedState) {
        stateFile.write(state)
    }

    override fun clearState() {
        stateFile.delete()
    }
}
