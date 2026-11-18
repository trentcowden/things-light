package com.trentcowden.things.cloud

import com.trentcowden.things.api.NotConfiguredException
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.OpStatus
import com.trentcowden.things.api.Relay
import com.trentcowden.things.api.RelayState
import com.trentcowden.things.api.RemoteOp
import com.trentcowden.things.api.UndoResult
import com.trentcowden.things.storage.VersionedJsonFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant
import java.time.LocalDate

/** A Things account: sign-in, and the history key once known. */
data class CloudAccount(val email: String, val password: String, val historyKey: String?)

/** Where [CloudRelay] keeps the replayed history. A fake in tests. */
interface HistoryStore {
    fun load(): StoredHistory?
    fun save(history: StoredHistory)
}

/** [CloudHistory] and which account it belongs to. */
@Serializable
data class StoredHistory(val account: String, val history: CloudHistory)

class FileHistoryStore(filesDir: File) : HistoryStore {
    /** 2: tags' parents (pn) kept. A new version reads the whole history again, once. */
    private val file = VersionedJsonFile(File(filesDir, "cloud.json"), StoredHistory.serializer(), 2)
    override fun load() = file.read()
    override fun save(history: StoredHistory) {
        file.write(history)
    }
}

/** How far the first download has got (entries read of [total]). */
data class Download(val read: Int, val total: Int) {
    val percent: Int get() = read * 100 / total.coerceAtLeast(1)
}

/**
 * Things Cloud as the sync engine's backend: [state] reads new history and rebuilds the
 * snapshot; [post] commits a change straight to the account, so it's in Things (and on
 * every device) once this returns.
 */
class CloudRelay(
    private val client: CloudClient,
    private val store: HistoryStore,
    private val account: () -> CloudAccount?,
    private val saveHistoryKey: (String?) -> Unit,
    private val today: () -> LocalDate = LocalDate::now,
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
) : Relay {
    private val mutex = Mutex()
    private var loadedFor: String? = null
    private var index = 0
    private val objects = HashMap<String, CloudObject>()

    private val _download = MutableStateFlow<Download?>(null)

    /** Set while a long download (the first sync) is under way. */
    val download: StateFlow<Download?> = _download.asStateFlow()

    override suspend fun state(): RelayState = mutex.withLock {
        pull()
        val now = Instant.now()
        RelayState(snapshot = buildSnapshot(objects, today(), now), snapshotReceivedAt = now.toString())
    }

    override suspend fun post(op: OpRequest): RemoteOp = mutex.withLock {
        pull()
        for (attempt in 1..2) {
            val items = Writes(objects, today(), nowSeconds()).itemsFor(op) ?: break // already in Things
            try {
                withKey { k -> client.commit(k, index, items) }
                break
            } catch (e: CommitConflict) {
                if (attempt == 2) throw com.trentcowden.things.api.RelayException("Things Cloud was busy. Try again.")
                pull() // someone else committed first: catch up and rebuild the change on top
            }
        }
        RemoteOp(
            id = op.id, kind = op.kind, status = OpStatus.APPLIED,
            thingsId = if (op.kind == OpKind.ADD) Ids.forOp(op.id) else null,
        )
    }

    /** Changes are made in Things as they're sent, so there's nothing to take back: send the opposite. */
    override suspend fun undo(id: String): UndoResult = UndoResult.AlreadySettled(OpStatus.APPLIED)

    /** The account's history key, signing in if it isn't known. */
    private suspend fun signIn(): String {
        val a = account() ?: throw NotConfiguredException()
        a.historyKey?.let { return it }
        return client.historyKey(a.email, a.password).also(saveHistoryKey)
    }

    /** Runs [block] with the history key, signing in again once if the key stopped working. */
    private suspend fun <T> withKey(block: suspend (String) -> T): T = try {
        block(signIn())
    } catch (e: HistoryKeyRejected) {
        saveHistoryKey(null)
        block(signIn())
    }

    /** Reads history entries not yet seen and replays them. */
    private suspend fun pull() {
        val email = account()?.email ?: throw NotConfiguredException()
        if (loadedFor != email) {
            objects.clear()
            index = 0
            store.load()?.takeIf { it.account == email }?.let {
                objects.putAll(it.history.objects)
                index = it.history.index
            }
            loadedFor = email
        }
        val startedAt = index
        var savedAt = index
        try {
            while (true) {
                val page = withKey { k -> client.items(k, index) }
                if (page.total < index) {
                    // The account's history is shorter than what we've read: it was reset. Start over.
                    objects.clear()
                    index = 0
                    savedAt = -1
                    continue
                }
                if (page.items.isEmpty()) break
                replay(objects, page.items)
                index += page.items.size
                if (page.total - startedAt > LONG_DOWNLOAD) _download.value = Download(index, page.total)
                if (index - savedAt >= SAVE_EVERY) {
                    save(email)
                    savedAt = index
                }
                if (index >= page.total) break
            }
        } finally {
            _download.value = null
            if (index != savedAt) save(email)
        }
    }

    private fun save(email: String) {
        store.save(StoredHistory(email, CloudHistory(index, HashMap(objects))))
    }

    private companion object {
        /** Show progress when this many entries are still to read. */
        const val LONG_DOWNLOAD = 2_000

        /** During a long download, save this often so an interruption doesn't start it over. */
        const val SAVE_EVERY = 5_000
    }
}
