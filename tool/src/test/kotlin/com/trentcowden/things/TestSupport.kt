package com.trentcowden.things

import com.trentcowden.things.model.Change
import com.trentcowden.things.model.OfflineException
import com.trentcowden.things.model.RejectedException
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.model.Task
import com.trentcowden.things.sync.Backend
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
 * Stand-in for Things Cloud: holds the account as [snapshot] (tests set what it would show),
 * records every change that reaches it, and can be [offline], refuse changes, or lose a reply.
 */
class FakeBackend : Backend {
    var snapshot = Snapshot()
    var offline = false

    /** The next send reaches the account, but its reply is lost. */
    var dropNextReply = false

    /** Refuses a change with this message (null: takes it). */
    var refuse: (Change) -> String? = { null }

    /** Every change that reached the account (op id → change), in order; a resend appears twice. */
    val sent = mutableListOf<Pair<String, Change>>()

    fun push(vararg tasks: Task) {
        snapshot = snapshot.copy(tasks = tasks.toList())
    }

    override suspend fun snapshot(): Snapshot {
        if (offline) throw OfflineException(IOException("offline"))
        return snapshot
    }

    override suspend fun send(id: String, change: Change) {
        if (offline) throw OfflineException(IOException("offline"))
        refuse(change)?.let { throw RejectedException(it) }
        sent += id to change
        if (dropNextReply) {
            dropNextReply = false
            throw OfflineException(IOException("reply lost"))
        }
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
        } catch (e: com.trentcowden.things.model.SlowDownException) {
            println("Things Cloud asked to slow down; trying again in ${wait / 1000}s")
            Thread.sleep(wait)
            wait = (wait * 2).coerceAtMost(30_000)
        }
    }
    return block()
}
