package com.trentcowden.things.sync

import com.trentcowden.things.api.ChecklistAction
import com.trentcowden.things.api.HeadingAction
import com.trentcowden.things.api.TagAction
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.api.NotConfiguredException
import com.trentcowden.things.api.OfflineException
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.OpStatus
import com.trentcowden.things.api.ListRef
import com.trentcowden.things.api.RejectedException
import com.trentcowden.things.api.Relay
import com.trentcowden.things.api.RelayException
import com.trentcowden.things.api.RemoteOp
import com.trentcowden.things.api.UnauthorizedException
import com.trentcowden.things.api.UndoResult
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
    val overlaid: Overlaid by lazy { overlay(cached?.state, queue) }
}

/**
 * The phone's side of sync: the local op queue, and the round trip to Things Cloud.
 *
 * Changes are made to the queue at once (so the screen updates instantly, with
 * or without signal) and saved. [sync] then sends what's unsent, in order (each
 * is made in Things as it's sent), and fetches the account's state, which then
 * includes them, so they leave the queue.
 *
 * Queue edits are guarded by a plain lock and never wait on the network; only
 * one [sync] runs at a time.
 */
class SyncEngine(
    private val relay: Relay,
    private val store: SyncStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private val syncMutex = Mutex()
    private val _view = MutableStateFlow(SyncView(cached = store.loadState(), queue = store.loadQueue()))
    val view: StateFlow<SyncView> = _view.asStateFlow()

    // ---- Changes made on the phone ---------------------------------------------------------

    /** Adds a to-do: to Today if [today], else the Inbox (or [list], a project or area). Returns its key. */
    fun add(title: String, today: Boolean, list: ListRef?): String {
        val id = newId()
        editQueue { q ->
            q.copy(
                ops = q.ops + LocalOp(
                    id = id, kind = OpKind.ADD, createdAt = clock(), title = title.trim(),
                    whenValue = if (today) "today" else null,
                    listId = list?.uuid, listTitle = list?.title,
                ),
            )
        }
        return "op:$id"
    }

    /** Completes [item], or reopens it if it's done. */
    fun toggle(item: TodoItem) {
        if (item.task.repeating) return // completing a repeating template would end the repeat
        editQueue { q ->
            val target = { op: LocalOp -> !op.cancelled && sameTask(op.task, item.key, q) }
            if (item.done) {
                // Undo the completion: cancel it if it hasn't been sent, else reopen.
                val complete = q.ops.lastOrNull { it.kind == OpKind.COMPLETE && target(it) && !it.rejected }
                if (complete != null && complete.status != OpStatus.APPLIED) cancel(q, complete.id)
                else q.copy(ops = q.ops + newOp(OpKind.UNCOMPLETE, item))
            } else {
                // Undo a reopen that hasn't applied yet, else complete.
                val reopen = q.ops.lastOrNull { it.kind == OpKind.UNCOMPLETE && target(it) && !it.rejected }
                if (reopen != null && reopen.status != OpStatus.APPLIED) cancel(q, reopen.id)
                else q.copy(ops = q.ops + newOp(OpKind.COMPLETE, item))
            }
        }
    }

    /**
     * Edits [item]: any of [title], [notes] ("" clears them), [whenValue]
     * (today | tomorrow | evening | anytime | someday | YYYY-MM-DD) and [deadline]
     * (YYYY-MM-DD, or "" to remove it). Null = unchanged.
     */
    fun update(
        item: TodoItem, title: String? = null, notes: String? = null, whenValue: String? = null, deadline: String? = null,
        /** Move it: to a project or area ([ListRef]), or the Inbox ([OpKind.INBOX] as its uuid). */
        moveTo: ListRef? = null,
        /** Its tags (uuids), replacing the ones it has. */
        tags: List<String>? = null,
    ) {
        val newTitle = title?.trim()?.takeIf { it.isNotEmpty() }?.take(500) // a title can't be cleared
        if (item.task.repeating || (newTitle == null && notes == null && whenValue == null && deadline == null && moveTo == null && tags == null)) return
        editQueue { q ->
            q.copy(
                ops = q.ops + LocalOp(
                    id = newId(), kind = OpKind.UPDATE, createdAt = clock(), task = item.key,
                    title = newTitle, notes = notes, whenValue = whenValue, deadline = deadline,
                    listId = moveTo?.uuid, listTitle = moveTo?.title, tags = tags,
                ),
            )
        }
    }

    /** Adds tag [title] (at the end of the list). Returns its id, the one it will have in Things. */
    fun addTag(title: String): String {
        val id = newId()
        editQueue { q -> q.copy(ops = q.ops + LocalOp(id = id, kind = OpKind.TAG, action = TagAction.ADD, createdAt = clock(), title = title.trim().take(200))) }
        return Ids.forOp(id)
    }

    /** Renames [tag]. */
    fun renameTag(tag: String, title: String) {
        val t = title.trim().take(200)
        if (t.isEmpty()) return
        editQueue { q -> q.copy(ops = q.ops + LocalOp(id = newId(), kind = OpKind.TAG, action = TagAction.RENAME, createdAt = clock(), item = tag, title = t)) }
    }

    /** Deletes [tag]; it comes off every to-do that has it, as in Things. */
    fun deleteTag(tag: String) {
        editQueue { q -> q.copy(ops = q.ops + LocalOp(id = newId(), kind = OpKind.TAG, action = TagAction.DELETE, createdAt = clock(), item = tag)) }
    }

    /** Deletes [item]: it goes to Things' Trash, where it can be put back. */
    fun trash(item: TodoItem) {
        editQueue { q -> q.copy(ops = q.ops + newOp(OpKind.TRASH, item)) }
    }

    /**
     * Ticks (or unticks) checklist item [index] of [item]. Undoing a tick that
     * hasn't been sent yet just cancels it.
     */
    fun check(item: TodoItem, index: Int, done: Boolean) {
        if (item.task.repeating) return // a repeating template's checklist is edited in Things
        val entry = item.task.checklist.getOrNull(index) ?: return
        editQueue { q ->
            val opposite = q.ops.lastOrNull {
                it.kind == OpKind.CHECK && !it.cancelled && !it.rejected && it.done == !done &&
                    it.status != OpStatus.APPLIED && sameTask(it.task, item.key, q) &&
                    (it.item == entry.uuid || (it.itemTitle == entry.title && it.itemIndex == index))
            }
            if (opposite != null) cancel(q, opposite.id)
            else q.copy(
                ops = q.ops + LocalOp(
                    id = newId(), kind = OpKind.CHECK, createdAt = clock(), task = item.key,
                    item = entry.uuid, itemTitle = entry.title, itemIndex = index, done = done,
                ),
            )
        }
    }

    /** Adds an item to the end of [item]'s checklist. */
    fun addChecklistItem(item: TodoItem, title: String) {
        val t = title.trim().take(1000)
        if (item.task.repeating || t.isEmpty()) return
        editQueue { q ->
            q.copy(ops = q.ops + LocalOp(id = newId(), kind = OpKind.CHECKLIST, action = ChecklistAction.ADD, createdAt = clock(), task = item.key, title = t))
        }
    }

    /** Renames checklist item [index] of [item]. */
    fun renameChecklistItem(item: TodoItem, index: Int, title: String) {
        val t = title.trim().take(1000)
        val entry = item.task.checklist.getOrNull(index) ?: return
        if (item.task.repeating || t.isEmpty() || t == entry.title) return
        editChecklistItem(item, index, ChecklistAction.RENAME, t)
    }

    /** Deletes checklist item [index] of [item]. */
    fun deleteChecklistItem(item: TodoItem, index: Int) {
        if (item.task.repeating || item.task.checklist.getOrNull(index) == null) return
        editChecklistItem(item, index, ChecklistAction.DELETE, null)
    }

    private fun editChecklistItem(item: TodoItem, index: Int, action: String, title: String?) {
        val entry = item.task.checklist[index]
        editQueue { q ->
            q.copy(
                ops = q.ops + LocalOp(
                    id = newId(), kind = OpKind.CHECKLIST, action = action, createdAt = clock(), task = item.key,
                    item = entry.uuid, itemTitle = entry.title, itemIndex = index, title = title,
                ),
            )
        }
    }

    /**
     * Gives to-dos new positions ([positions], key → position, in [ordering]), and moves [task]
     * to [section] if given (another heading, or This Evening; see OpRequest.section). Reorders
     * in a row not yet sent merge into one change, so tapping an arrow several times sends one commit.
     */
    fun move(positions: Map<String, Int>, ordering: String, task: String? = null, section: String? = null) {
        if (positions.isEmpty()) return
        editQueue { q ->
            val last = q.ops.lastOrNull()
            // Into another section is a change of its own; plain reorders merge.
            if (section == null && last != null && last.kind == OpKind.MOVE && last.ordering == ordering && last.section == null &&
                !last.attempted && !last.cancelled
            ) {
                q.copy(ops = q.ops.dropLast(1) + last.copy(positions = last.positions.orEmpty() + positions))
            } else {
                q.copy(
                    ops = q.ops + LocalOp(
                        id = newId(), kind = OpKind.MOVE, createdAt = clock(), positions = positions, ordering = ordering,
                        task = task.takeIf { section != null }, section = section,
                    ),
                )
            }
        }
    }

    /** Adds heading [title] at the bottom of [project]. Returns its id, the one it will have in Things. */
    fun addHeading(project: String, title: String): String {
        val id = newId()
        editQueue { q ->
            q.copy(ops = q.ops + LocalOp(id = id, kind = OpKind.HEADING, action = HeadingAction.ADD, createdAt = clock(), listId = project, title = title.trim().take(500)))
        }
        return Ids.forOp(id)
    }

    /** Renames [heading]. */
    fun renameHeading(heading: String, title: String) {
        val t = title.trim().take(500)
        if (t.isEmpty()) return
        editQueue { q -> q.copy(ops = q.ops + LocalOp(id = newId(), kind = OpKind.HEADING, action = HeadingAction.RENAME, createdAt = clock(), item = heading, title = t)) }
    }

    /** Deletes [heading]; its to-dos move up into the section above, as in Things. */
    fun deleteHeading(heading: String) {
        editQueue { q -> q.copy(ops = q.ops + LocalOp(id = newId(), kind = OpKind.HEADING, action = HeadingAction.DELETE, createdAt = clock(), item = heading)) }
    }

    /** Forgets the last fetched state (signed in to another account): the screens show loading until the next sync. */
    fun forgetState() = synchronized(lock) {
        store.clearState()
        _view.update { it.copy(cached = null, problem = null, problemMessage = null) }
    }

    /** Hides a failure from Problems for good. */
    fun dismiss(failureId: String) {
        editQueue { q ->
            q.copy(ops = q.ops.filterNot { it.id == failureId }, ignored = q.ignored + (failureId to clock()))
        }
    }

    private fun newOp(kind: String, item: TodoItem) =
        LocalOp(id = newId(), kind = kind, createdAt = clock(), task = item.key, taskCopy = item.task)

    private fun cancel(q: LocalQueue, id: String): LocalQueue {
        val op = q.ops.first { it.id == id }
        // Never posted: just forget it. Otherwise the relay may have it; sync asks it to delete.
        return if (!op.attempted) q.copy(ops = q.ops.filterNot { it.id == id })
        else q.copy(ops = q.ops.map { if (it.id == id) it.copy(cancelled = true) else it })
    }

    /** Whether [ref] ("uuid" or "op:<id>") and [key] name the same to-do. */
    private fun sameTask(ref: String?, key: String, q: LocalQueue): Boolean {
        if (ref == null) return false
        if (ref == key) return true
        val aliases = aliasesOf(_view.value.cached?.state, q)
        return (aliases[ref] ?: ref) == (aliases[key] ?: key)
    }

    // ---- Sync ------------------------------------------------------------------------------

    /**
     * Sends unsent ops and undos, then fetches the relay's state. Calls queue up
     * behind a running sync, so a change made during one is sent by the next.
     */
    suspend fun sync() = syncMutex.withLock {
        _view.update { it.copy(syncing = true) }
        val problem = try {
            flush()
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
            SyncProblem.OTHER to ((e as? RelayException)?.message ?: "Couldn't sync: ${e.message ?: e::class.simpleName}")
        }
        _view.update { it.copy(syncing = false, problem = problem?.first, problemMessage = problem?.second) }
    }

    /** Posts unsent ops and carries out undos, oldest first. Stops at the first network failure. */
    private suspend fun flush() {
        // Two passes: an undo made while its op was being posted is handled in the second.
        repeat(2) {
            for (id in queue().ops.map { it.id }) {
                val op = queue().ops.firstOrNull { it.id == id } ?: continue
                when {
                    op.cancelled -> undoOnRelay(op)
                    !op.sent && !op.rejected -> post(op)
                }
            }
        }
    }

    private suspend fun post(op: LocalOp) {
        updateOp(op.id) { it.copy(attempted = true) }
        val remote = try {
            relay.post(op.toRequest())
        } catch (e: RejectedException) {
            updateOp(op.id) { it.copy(status = OpStatus.FAILED, error = e.message) }
            return
        }
        updateOp(op.id) { it.copy(sentAt = clock()).withRemote(remote) }
    }

    private suspend fun undoOnRelay(op: LocalOp) {
        if (!op.attempted) {
            editQueue { q -> q.copy(ops = q.ops.filterNot { it.id == op.id }) }
            return
        }
        // Posted (perhaps without a reply): ask the relay to drop it. 404 = it never arrived.
        when (val result = relay.undo(op.id)) {
            UndoResult.Deleted, UndoResult.NotFound -> editQueue { q ->
                // An older cached state may still list it: keep it out of the overlay.
                q.copy(ops = q.ops.filterNot { it.id == op.id }, ignored = q.ignored + (op.id to clock()))
            }
            is UndoResult.AlreadySettled -> editQueue { q ->
                if (result.status == OpStatus.APPLIED) {
                    // Too late to cancel: it happened in Things, so send the opposite.
                    val opposite = when (op.kind) {
                        OpKind.COMPLETE -> LocalOp(id = newId(), kind = OpKind.UNCOMPLETE, createdAt = clock(), task = op.task, taskCopy = op.taskCopy)
                        OpKind.UNCOMPLETE -> LocalOp(id = newId(), kind = OpKind.COMPLETE, createdAt = clock(), task = op.task, taskCopy = op.taskCopy)
                        OpKind.CHECK -> op.copy(
                            id = newId(), createdAt = clock(), done = op.done != true,
                            attempted = false, sentAt = null, status = OpStatus.PENDING, thingsId = null, error = null, cancelled = false,
                        )
                        else -> null
                    }
                    val restored = q.ops.map { if (it.id == op.id) it.copy(cancelled = false, status = OpStatus.APPLIED) else it }
                    q.copy(ops = if (opposite == null) restored else restored + opposite)
                } else {
                    // Skipped or failed: nothing happened in Things.
                    q.copy(ops = q.ops.filterNot { it.id == op.id }, ignored = q.ignored + (op.id to clock()))
                }
            }
        }
    }

    private suspend fun fetch() {
        val startedAt = clock()
        val state = relay.state()
        val cached = CachedState(state, startedAt)
        store.saveState(cached)
        val remote = state.ops.associateBy { it.id }
        fun reflected(op: LocalOp) = remote[op.id] == null && op.sent && op.sentAt!! <= startedAt && !op.cancelled

        // An add leaving the queue must leave behind which Things to-do it became, or
        // "op:<id>" references can't find it. The relay stops listing an add once the
        // snapshot has it, often before we ever saw its things_id: resending the same id
        // returns the existing op (a lookup; it is never added twice).
        val learned = HashMap<String, String>()
        for (op in queue().ops) {
            if (op.kind != OpKind.ADD || op.thingsId != null || op.id in queue().aliases || !reflected(op)) continue
            if (clock() - op.sentAt!! > LOOKUP_WINDOW_MS) continue // the relay may have pruned it; resending could add it again
            val r = try {
                relay.post(op.toRequest())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            r?.thingsId?.let { learned[op.id] = it }
        }

        synchronized(lock) {
            val q = _view.value.queue
            val aliases = LinkedHashMap(q.aliases)
            aliases.putAll(learned)
            val ops = q.ops.mapNotNull { op ->
                val r = remote[op.id]
                val updated = if (r != null) op.withRemote(r) else op
                if (updated.kind == OpKind.ADD) updated.thingsId?.let { aliases[updated.id] = it }
                when {
                    r != null -> updated
                    // A reflected add whose Things id we still don't know: keep it, look it up next time.
                    reflected(op) && op.kind == OpKind.ADD && op.id !in aliases &&
                        clock() - op.sentAt!! <= LOOKUP_WINDOW_MS -> op
                    // Acknowledged before this fetch began and no longer listed: the
                    // snapshot reflects it (or it settled long ago). Done with it.
                    reflected(op) -> null
                    else -> op
                }
            }
            val ignored = q.ignored.filter { (id, at) -> id in remote || at > startedAt }
            val newQueue = LocalQueue(ops, ignored, aliases.entries.toList().takeLast(MAX_ALIASES).associate { it.key to it.value })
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

    private companion object {
        /** Only look up adds sent this recently; the relay keeps settled ops for 30 days. */
        const val LOOKUP_WINDOW_MS = 7L * 24 * 3600 * 1000
        const val MAX_ALIASES = 200
    }

    private fun LocalOp.withRemote(r: RemoteOp) = copy(status = r.status, thingsId = r.thingsId ?: thingsId, error = r.error)
}
