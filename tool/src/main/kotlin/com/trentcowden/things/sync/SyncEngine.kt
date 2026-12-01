package com.trentcowden.things.sync

import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.ListRef
import com.trentcowden.things.model.NotConfiguredException
import com.trentcowden.things.model.OfflineException
import com.trentcowden.things.model.Ordering
import com.trentcowden.things.model.RejectedException
import com.trentcowden.things.model.SyncException
import com.trentcowden.things.model.UnauthorizedException
import com.trentcowden.things.storage.CachedState
import com.trentcowden.things.storage.LocalOp
import com.trentcowden.things.storage.LocalQueue
import com.trentcowden.things.storage.SyncStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Why the last sync didn't get through, if it didn't. */
enum class SyncProblem { OFFLINE, UNAUTHORIZED, NOT_CONFIGURED, OTHER }

/** Everything the screens show, as one value. */
data class SyncView(
    val cached: CachedState? = null,
    val queue: LocalQueue = LocalQueue(),
    val syncing: Boolean = false,
    val problem: SyncProblem? = null,
    /** Message for [SyncProblem.OTHER]. */
    val problemMessage: String? = null,
) {
    val overlaid: Overlaid by lazy { overlay(cached?.snapshot, queue) }
}

/**
 * The phone's side of sync: the queue of changes made here, and the round trip to the account.
 *
 * Changes go into the queue at once (so the screen updates instantly, with or without signal)
 * and are saved. [sync] sends what's unsent, in order (each is in Things once sent), then
 * fetches the account, which then shows them, so they leave the queue.
 *
 * Queue edits are guarded by a plain lock and never wait on the network; only one [sync]
 * runs at a time.
 */
class SyncEngine(
    private val backend: Backend,
    private val store: SyncStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private val syncMutex = Mutex()
    private val _view = MutableStateFlow(SyncView(cached = store.loadState(), queue = store.loadQueue()))
    val view: StateFlow<SyncView> = _view.asStateFlow()

    // ---- Changes made on the phone ---------------------------------------------------------

    /** Queues [change]; returns its op's id. */
    private fun queue(change: Change): String {
        val id = newId()
        editQueue { q -> q.copy(ops = q.ops + LocalOp(id, clock(), change)) }
        return id
    }

    /** Adds a to-do: to Today if [today], else the Inbox (or [list], a project or area). Returns its Things id. */
    fun add(title: String, today: Boolean, list: ListRef?): String =
        Ids.forOp(queue(Change.Add(title.trim(), today, list?.uuid, list?.title)))

    /**
     * Completes [item], or reopens it if it's done. Undoing one not yet tried just drops it;
     * otherwise (it may be in Things) the opposite is sent.
     */
    fun toggle(item: TodoItem) {
        if (item.task.repeating) return // completing a repeating template would end the repeat
        editQueue { q ->
            val untried = q.ops.lastOrNull { op ->
                !op.attempted && !op.failed && op.change.task == item.key &&
                    (if (item.done) op.change is Change.Complete else op.change is Change.Reopen)
            }
            when {
                untried != null -> q.copy(ops = q.ops - untried)
                item.done -> q.copy(ops = q.ops + LocalOp(newId(), clock(), Change.Reopen(item.key, item.task)))
                else -> q.copy(ops = q.ops + LocalOp(newId(), clock(), Change.Complete(item.key, item.task)))
            }
        }
    }

    /**
     * Edits [item]: any of [title], [notes] ("" clears them), [whenValue] (today | tomorrow |
     * evening | anytime | someday | YYYY-MM-DD), [deadline] (YYYY-MM-DD, or "" to remove it),
     * [moveTo] (a project or area, or [Change.INBOX] as its uuid), [tags] (uuids), [reminder]
     * (seconds after midnight on its start date, or [Change.NO_REMINDER]). Null = unchanged.
     */
    fun update(
        item: TodoItem,
        title: String? = null,
        notes: String? = null,
        whenValue: String? = null,
        deadline: String? = null,
        moveTo: ListRef? = null,
        tags: List<String>? = null,
        reminder: Int? = null,
    ) {
        val newTitle = title?.trim()?.takeIf { it.isNotEmpty() }?.take(500) // a title can't be cleared
        val edit = Change.Edit(item.key, newTitle, notes, whenValue, deadline, moveTo?.uuid, moveTo?.title, tags, reminder)
        if (item.task.repeating || edit == Change.Edit(item.key)) return
        queue(edit)
    }

    /** Deletes [item]: it goes to Things' Trash, where it can be put back. */
    fun trash(item: TodoItem) {
        queue(Change.Trash(item.key))
    }

    /** Ticks (or unticks) checklist item [index] of [item]. Undoing a tick not yet tried just drops it. */
    fun check(item: TodoItem, index: Int, done: Boolean) {
        if (item.task.repeating) return // a repeating template's checklist is edited in Things
        val entry = item.task.checklist.getOrNull(index) ?: return
        editQueue { q ->
            val opposite = q.ops.lastOrNull { op ->
                val c = op.change
                !op.attempted && !op.failed && c is Change.Tick && c.task == item.key && c.done == !done &&
                    (c.item == entry.uuid || (c.itemTitle == entry.title && c.itemIndex == index))
            }
            if (opposite != null) q.copy(ops = q.ops - opposite)
            else q.copy(ops = q.ops + LocalOp(newId(), clock(), Change.Tick(item.key, entry.uuid, entry.title, index, done)))
        }
    }

    /** Adds an item to the end of [item]'s checklist. */
    fun addChecklistItem(item: TodoItem, title: String) {
        val t = title.trim().take(1000)
        if (item.task.repeating || t.isEmpty()) return
        queue(Change.AddChecklistItem(item.key, t))
    }

    /** Renames checklist item [index] of [item]. */
    fun renameChecklistItem(item: TodoItem, index: Int, title: String) {
        val t = title.trim().take(1000)
        val entry = item.task.checklist.getOrNull(index) ?: return
        if (item.task.repeating || t.isEmpty() || t == entry.title) return
        queue(Change.RenameChecklistItem(item.key, entry.uuid, entry.title, index, t))
    }

    /** Deletes checklist item [index] of [item]. */
    fun deleteChecklistItem(item: TodoItem, index: Int) {
        val entry = item.task.checklist.getOrNull(index) ?: return
        if (item.task.repeating) return
        queue(Change.DeleteChecklistItem(item.key, entry.uuid, entry.title, index))
    }

    /**
     * Gives to-dos (or headings) new positions ([positions], in [ordering]), and moves [task]
     * to [section] if given (another heading, or This Evening; see [Change.Reorder]). Reorders
     * in a row not yet tried merge into one change, so tapping an arrow several times sends one.
     */
    fun move(positions: Map<String, Int>, ordering: Ordering, task: String? = null, section: String? = null) {
        if (positions.isEmpty()) return
        editQueue { q ->
            val last = q.ops.lastOrNull()
            val lastChange = last?.change
            if (section == null && lastChange is Change.Reorder && lastChange.ordering == ordering && lastChange.section == null && !last.attempted) {
                q.copy(ops = q.ops.dropLast(1) + last.copy(change = lastChange.copy(positions = lastChange.positions + positions)))
            } else {
                q.copy(ops = q.ops + LocalOp(newId(), clock(), Change.Reorder(positions, ordering, task.takeIf { section != null }, section)))
            }
        }
    }

    /** Adds heading [title] at the bottom of [project]. Returns its Things id. */
    fun addHeading(project: String, title: String): String = Ids.forOp(queue(Change.AddHeading(project, title.trim().take(500))))

    /** Renames [heading]. */
    fun renameHeading(heading: String, title: String) {
        title.trim().take(500).takeIf { it.isNotEmpty() }?.let { queue(Change.RenameHeading(heading, it)) }
    }

    /** Deletes [heading]; its to-dos move up into the section above, as in Things. */
    fun deleteHeading(heading: String) {
        queue(Change.DeleteHeading(heading))
    }

    /** Adds tag [title] (at the end of the list). Returns its Things id. */
    fun addTag(title: String): String = Ids.forOp(queue(Change.AddTag(title.trim().take(200))))

    /** Renames [tag]. */
    fun renameTag(tag: String, title: String) {
        title.trim().take(200).takeIf { it.isNotEmpty() }?.let { queue(Change.RenameTag(tag, it)) }
    }

    /** Deletes [tag]; it comes off every to-do that has it, as in Things. */
    fun deleteTag(tag: String) {
        queue(Change.DeleteTag(tag))
    }

    /** Forgets the last fetched state (signed in to another account): the screens show loading until the next sync. */
    fun forgetState() = synchronized(lock) {
        store.clearState()
        _view.update { it.copy(cached = null, problem = null, problemMessage = null) }
    }

    /** Drops a change Things refused, from Problems. */
    fun dismiss(failureId: String) {
        editQueue { q -> q.copy(ops = q.ops.filterNot { it.id == failureId }) }
    }

    // ---- Sync ------------------------------------------------------------------------------

    /**
     * Sends unsent changes, then fetches the account. Calls queue up behind a running sync, so
     * a change made during one is sent by the next.
     */
    suspend fun sync() = syncMutex.withLock {
        _view.update { it.copy(syncing = true) }
        val problem = try {
            send()
            fetch()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: OfflineException) {
            SyncProblem.OFFLINE to null
        } catch (e: UnauthorizedException) {
            SyncProblem.UNAUTHORIZED to e.message
        } catch (e: NotConfiguredException) {
            SyncProblem.NOT_CONFIGURED to e.message
        } catch (e: Exception) {
            SyncProblem.OTHER to ((e as? SyncException)?.message ?: "Couldn't sync: ${e.message ?: e::class.simpleName}")
        }
        _view.update { it.copy(syncing = false, problem = problem?.first, problemMessage = problem?.second) }
    }

    /** Sends unsent changes, oldest first. Stops at the first that can't go (offline, say); a refused one is marked and skipped. */
    private suspend fun send() {
        for (id in queue().ops.map { it.id }) {
            val op = queue().ops.firstOrNull { it.id == id } ?: continue // undone meanwhile
            if (op.sent || op.failed) continue
            updateOp(id) { it.copy(attempted = true) }
            try {
                backend.send(op.id, op.change)
                updateOp(id) { it.copy(sentAt = clock()) }
            } catch (e: RejectedException) {
                updateOp(id) { it.copy(error = e.message ?: "Things couldn't make this change.") }
            }
        }
    }

    /** Fetches the account; changes sent before the fetch began are in it now, so they leave the queue. */
    private suspend fun fetch() {
        val startedAt = clock()
        val cached = CachedState(backend.snapshot(), startedAt)
        store.saveState(cached)
        synchronized(lock) {
            val q = _view.value.queue
            val newQueue = q.copy(ops = q.ops.filterNot { it.sentAt != null && it.sentAt <= startedAt })
            if (newQueue != q) store.saveQueue(newQueue)
            _view.update { it.copy(cached = cached, queue = newQueue) }
        }
    }

    // ---- Queue plumbing --------------------------------------------------------------------

    private fun queue() = _view.value.queue

    private fun editQueue(change: (LocalQueue) -> LocalQueue) = synchronized(lock) {
        val before = _view.value.queue
        val after = change(before)
        if (after != before) {
            store.saveQueue(after)
            _view.update { it.copy(queue = after) }
        }
    }

    private fun updateOp(id: String, change: (LocalOp) -> LocalOp) = editQueue { q ->
        q.copy(ops = q.ops.map { if (it.id == id) change(it) else it })
    }
}
