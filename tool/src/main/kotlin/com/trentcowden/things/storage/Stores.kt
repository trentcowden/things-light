package com.trentcowden.things.storage

import com.trentcowden.things.api.RelayState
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

/** The last state fetched from the relay, so the tool opens instantly and offline. */
@Serializable
data class CachedState(
    val state: RelayState,
    /** Millis when the fetch that produced it started. */
    val fetchedAt: Long,
)

/** [SyncStore] on versioned JSON files in the tool's private storage. */
class FileSyncStore(filesDir: File) : SyncStore {
    private val queueFile = VersionedJsonFile(File(filesDir, "queue.json"), LocalQueue.serializer(), 1)
    private val stateFile = VersionedJsonFile(File(filesDir, "state.json"), CachedState.serializer(), 1)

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
