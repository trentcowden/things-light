package com.trentcowden.things.sync

import com.trentcowden.things.api.Heading
import com.trentcowden.things.api.Ordering

/** Room left between neighbours when renumbering, and beyond the ends when moving to one. */
private const val GAP = 512

/** A to-do's position in [ordering]: Things' ti in Today, else its ix. */
fun position(item: TodoItem, ordering: String): Int =
    if (ordering == Ordering.TODAY) item.task.order else item.task.index ?: 0

/**
 * Which to-dos in a section can be moved, in the order shown: not ones completed on this
 * screen, nor ones added here that Things hasn't numbered yet (they're shown last, whatever
 * their position). In a project, later ones (shown by date) can't be either.
 */
fun movable(items: List<TodoItem>, inProject: Boolean): List<TodoItem> =
    items.filter { !it.done && !(it.waiting && it.key.startsWith("op:")) && !(inProject && isLater(it.task)) }

/**
 * New positions after moving [run]`[from]` one place up or down, or null if it's already at
 * that end. As Things does: the moved to-do goes halfway between its new neighbours; where
 * there's no room between them (Things often leaves several at the same position), the
 * whole run is renumbered and only the to-dos whose position changes are returned.
 */
fun moveOne(run: List<TodoItem>, from: Int, up: Boolean, ordering: String): Map<String, Int>? =
    moveKeyed(run.map { it.key to position(it, ordering) }, from, up)

/** [moveOne] for anything with a key and a position (to-dos, headings), in the order shown. */
fun moveKeyed(run: List<Pair<String, Int>>, from: Int, up: Boolean): Map<String, Int>? {
    val to = if (up) from - 1 else from + 1
    if (from !in run.indices || to !in run.indices) return null
    val moved = run[from]
    val order = run.toMutableList().apply { removeAt(from); add(to, moved) }
    val before = order.getOrNull(to - 1)?.second
    val after = order.getOrNull(to + 1)?.second
    // Strictly between its neighbours, it shows there whatever order ties elsewhere fall in.
    val fits = when {
        before != null && after != null -> if (after - before >= 2) Math.floorDiv(before + after, 2) else null
        before != null -> before + GAP
        after != null -> after - GAP
        else -> null
    }
    if (fits != null) return mapOf(moved.first to fits)
    val start = run.minOf { it.second }
    val old = run.toMap()
    return order.withIndex()
        .associate { (i, entry) -> entry.first to start + i * GAP }
        .filter { (key, value) -> old[key] != value }
}

/** Moving heading [key] one place up or down among its project's [headings] (its to-dos go with it), or null. */
fun moveHeading(headings: List<Heading>, key: String, up: Boolean): Move? {
    val run = headings.sortedWith(compareBy({ it.index }, { it.uuid })).map { it.uuid to it.index }
    return moveKeyed(run, run.indexOfFirst { it.first == key }, up)?.let { Move(it) }
}

/** A move: new positions, and the section the moved to-do goes to if it changes ([Section.target]). */
data class Move(val positions: Map<String, Int>, val section: String? = null)

/**
 * Moving [key] one place up or down in [sections] (as shown, with [runs] the movable to-dos of
 * each, see [movable]), or null if it can't go that way. Within its section it swaps with its
 * neighbour ([moveOne]); from the end of one it goes into the next section that takes moves in
 * that direction (empty ones too), at the near end: the top going down, the bottom going up.
 */
fun moveIn(sections: List<Section>, runs: List<List<TodoItem>>, key: String, up: Boolean, ordering: String): Move? {
    val from = runs.indexOfFirst { run -> run.any { it.key == key } }
    if (from < 0) return null
    val run = runs[from]
    val at = run.indexOfFirst { it.key == key }
    moveOne(run, at, up, ordering)?.let { return Move(it) }
    if (sections[from].target == null) return null
    val to = if (up) from - 1 else from + 1
    val target = sections.getOrNull(to)?.target ?: return null
    val there = runs[to]
    val position = if (up) there.lastOrNull()?.let { position(it, ordering) + GAP } ?: 0
    else there.firstOrNull()?.let { position(it, ordering) - GAP } ?: 0
    return Move(mapOf(key to position), target)
}

