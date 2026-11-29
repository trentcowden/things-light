package com.trentcowden.things.cloud

import com.trentcowden.things.model.Change
import com.trentcowden.things.model.NotConfiguredException
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.model.SyncException
import com.trentcowden.things.sync.Backend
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

/** Where [ThingsCloud] keeps the replayed history. A fake in tests. */
interface HistoryStore {
    fun load(): StoredHistory?
    fun save(history: StoredHistory)
}

/** [CloudHistory] and which account it belongs to. */
@Serializable
data class StoredHistory(val account: String, val history: CloudHistory)

class FileHistoryStore(filesDir: File) : HistoryStore {
    /** 2: tags' parents (pn) kept. 3: reminder times (ato) kept. A new version reads the whole history again, once. */
    private val file = VersionedJsonFile(File(filesDir, "cloud.json"), StoredHistory.serializer(), 3)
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
 * The account in Things Cloud, as the sync engine's [Backend]: [snapshot] reads new history and
 * rebuilds the account; [send] commits a change straight to it, so it's in Things (and on
 * every device) once this returns.
 */
class ThingsCloud(
    private val client: CloudClient,
    private val store: HistoryStore,
    private val account: () -> CloudAccount?,
    private val saveHistoryKey: (String?) -> Unit,
    private val today: () -> LocalDate = LocalDate::now,
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
) : Backend {
    private val mutex = Mutex()
    private var loadedFor: String? = null
    private var index = 0
    private val objects = HashMap<String, CloudObject>()

    private val _download = MutableStateFlow<Download?>(null)

    /** Set while a long download (the first sync) is under way. */
    val download: StateFlow<Download?> = _download.asStateFlow()

    override suspend fun snapshot(): Snapshot = mutex.withLock {
        pull()
        buildSnapshot(objects, today(), Instant.now())
    }

    override suspend fun send(id: String, change: Change): Unit = mutex.withLock {
        pull()
        for (attempt in 1..2) {
            val items = Writes(objects, today(), nowSeconds()).itemsFor(id, change) ?: return@withLock // nothing to send
            try {
                withKey { k -> client.commit(k, index, items) }
                return@withLock
            } catch (e: CommitConflict) {
                if (attempt == 2) throw SyncException("Things Cloud was busy. Try again.")
                pull() // someone else committed first: catch up and rebuild the change on top
            }
        }
    }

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
