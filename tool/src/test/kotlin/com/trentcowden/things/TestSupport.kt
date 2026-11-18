package com.trentcowden.things

import com.trentcowden.things.api.OfflineException
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.OpStatus
import com.trentcowden.things.api.RejectedException
import com.trentcowden.things.api.Relay
import com.trentcowden.things.api.RelayState
import com.trentcowden.things.api.RemoteOp
import com.trentcowden.things.api.Snapshot
import com.trentcowden.things.api.Task
import com.trentcowden.things.api.UndoResult
import com.trentcowden.things.storage.CachedState
import com.trentcowden.things.storage.LocalQueue
import com.trentcowden.things.storage.SyncStore
import com.trentcowden.things.storage.TokenCipher
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Stand-in for the Android Keystore cipher: reversible, and visibly not plain text. */
object FakeCipher : TokenCipher {
    override fun seal(plain: String) = "sealed:" + plain.reversed()
    override fun open(sealed: String) = sealed.removePrefix("sealed:").reversed().takeIf { sealed.startsWith("sealed:") }
}

fun tempDir(): File = Files.createTempDirectory("things-test").toFile().also { it.deleteOnExit() }

class MemoryStore : SyncStore {
    var queue = LocalQueue()
    var state: CachedState? = null
    override fun loadQueue() = queue
    override fun saveQueue(queue: LocalQueue) {
        this.queue = queue
    }
    override fun loadState() = state
    override fun saveState(state: CachedState) {
        this.state = state
    }
    override fun clearState() {
        state = null
    }
}

/** A clock tests move by hand. */
class TestClock(var now: Long = 1_000_000L) {
    fun tick(ms: Long = 1000) {
        now += ms
    }
    operator fun invoke() = now.also { now += 1 } // every reading is later than the last
}

fun task(uuid: String, title: String = uuid, list: String = "today", order: Int = 0, evening: Boolean = false, project: String? = null) =
    Task(uuid = uuid, title = title, list = list, order = order, evening = evening, projectTitle = project)

/**
 * In-memory relay with server.ts's rules, plus a "Mac" that applies ops and
 * pushes snapshots. Timestamps come from [clock], so ordering is deterministic.
 */
class FakeRelay(private val clock: TestClock) : Relay {
    private data class Row(val seq: Int, val op: RemoteOp, val settledAt: Long? = null)

    private val rows = LinkedHashMap<String, Row>()
    private var seq = 0
    var snapshot: Snapshot? = Snapshot(tasks = emptyList())
    private var snapshotAt = 0L
    var macLastSeen: String? = null

    var offline = false
    /** The next post reaches the relay but the reply is lost. */
    var dropNextReply = false
    val posted = mutableListOf<String>()
    val deleted = mutableListOf<String>()

    override suspend fun state(): RelayState {
        if (offline) throw OfflineException(IOException("offline"))
        val ops = rows.values.filter {
            it.op.status == OpStatus.PENDING || (it.settledAt != null && it.settledAt > snapshotAt)
        }.sortedBy { it.seq }.map { it.op }
        return RelayState(snapshot, null, macLastSeen, ops)
    }

    override suspend fun post(op: OpRequest): RemoteOp {
        if (offline) throw OfflineException(IOException("offline"))
        if (op.kind == "add" && op.title.isNullOrBlank()) throw RejectedException("title is required (max 500 chars)")
        posted += op.id
        val existing = rows[op.id]
        val result = existing?.op ?: RemoteOp(
            id = op.id, kind = op.kind, title = op.title, whenValue = op.whenValue, listId = op.listId, task = op.task,
            notes = op.notes, item = op.item, itemTitle = op.itemTitle, itemIndex = op.itemIndex, done = op.done, action = op.action,
        ).also { rows[op.id] = Row(++seq, it) }
        if (dropNextReply) {
            dropNextReply = false
            throw OfflineException(IOException("reply lost"))
        }
        return result
    }

    override suspend fun undo(id: String): UndoResult {
        if (offline) throw OfflineException(IOException("offline"))
        val row = rows[id] ?: return UndoResult.NotFound
        if (row.op.status != OpStatus.PENDING) return UndoResult.AlreadySettled(row.op.status)
        rows.remove(id)
        deleted += id
        return UndoResult.Deleted
    }

    fun op(id: String) = rows[id]?.op
    fun pendingIds() = rows.values.filter { it.op.status == OpStatus.PENDING }.map { it.op.id }

    /** The Mac settles an op. */
    fun settle(id: String, status: String = OpStatus.APPLIED, thingsId: String? = null, error: String? = null) {
        val row = rows.getValue(id)
        rows[id] = row.copy(op = row.op.copy(status = status, thingsId = thingsId, error = error), settledAt = clock())
    }

    /** The Mac pushes a snapshot. */
    fun push(tasks: List<Task>) {
        snapshot = Snapshot(generatedAt = "now", tasks = tasks)
        snapshotAt = clock()
    }
}

/**
 * [block], waiting and trying again (up to ~3 minutes) while Things Cloud asks to slow down:
 * the real-cloud tests make many changes in a row, more than it takes at once. The app does
 * the same by leaving the change queued for the next sync.
 */
fun <T> slowly(block: () -> T): T {
    var wait = 5_000L
    repeat(8) {
        try {
            return block()
        } catch (e: com.trentcowden.things.api.SlowDownException) {
            println("Things Cloud asked to slow down; trying again in ${wait / 1000}s")
            Thread.sleep(wait)
            wait = (wait * 2).coerceAtMost(30_000)
        }
    }
    return block()
}
