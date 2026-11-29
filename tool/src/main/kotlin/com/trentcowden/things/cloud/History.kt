package com.trentcowden.things.cloud

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** One Things object (to-do, project, heading, checklist item, area or tag), rebuilt from history. */
@Serializable
data class CloudObject(
    /** Task | ChecklistItem | Area | Tag (the entity name without its version number). */
    val kind: String,
    /** The fields this tool reads, by their wire names (see [KEPT_FIELDS]). */
    val fields: Map<String, JsonElement> = emptyMap(),
    /** Notes, as plain text (history sends them as text or as patches to the previous text). */
    val note: String = "",
)

/** Everything the phone knows of the account: the objects, and how far through the history it has read. */
@Serializable
data class CloudHistory(
    /** Number of history entries replayed; the next read starts here. */
    val index: Int = 0,
    val objects: Map<String, CloudObject> = emptyMap(),
)

/**
 * Wire field names (Things Cloud's own) the tool uses; the rest are dropped to keep what's
 * stored small. tp type (0 to-do, 1 project, 2 heading), ss status (0 open, 2 cancelled,
 * 3 done), tr trashed, st start (0 Inbox, 1 Anytime, 2 Someday), sr start date, tir date it's
 * shown in Today, sb evening, tt title, ix position, ti position in Today, pr project, ar area,
 * agr heading, ts (checklist item's) to-do, tg tags, dd deadline, rr repeat rule (repeating
 * template), sp completion date, lt in the Inbox, pn a tag's parent tag, ato reminder time
 * (seconds after midnight, local time, on the start date). Keeping a new field
 * means bumping FileHistoryStore's version, so the history is read again with it.
 */
val KEPT_FIELDS = setOf(
    "tp", "ss", "tr", "st", "sr", "tir", "sb", "tt", "ix", "ti", "pr", "ar", "agr", "ts", "tg",
    "dd", "rr", "sp", "lt", "ato",
    // Tags: the tag a tag is nested under.
    "pn",
)

/** Entity names from before Things Cloud's id migration: they name objects by their old ids. */
private val LEGACY_KINDS = setOf(
    "Task", "Task3", "Task4", "ChecklistItem", "ChecklistItem2", "Area", "Area2", "Tag", "Tag3", "Tombstone",
)
private val REFERENCE_FIELDS = listOf("pr", "ar", "agr", "ts", "tg")
private val KEPT_KINDS = setOf("Task", "ChecklistItem", "Area", "Tag")

/**
 * Applies history [entries] (each: object id → {t: 0 create | 1 modify | 2 delete, e: entity,
 * p: changed fields}) to [objects], oldest first.
 */
fun replay(objects: MutableMap<String, CloudObject>, entries: List<JsonObject>) {
    for (entry in entries) {
        for ((rawId, element) in entry) {
            val item = element as? JsonObject ?: continue
            val entity = (item["e"] as? JsonPrimitive)?.contentOrNull ?: continue
            val kind = entity.trimEnd { it.isDigit() }
            val legacy = entity in LEGACY_KINDS
            val id = if (legacy) Ids.fromLegacy(rawId) else rawId
            var p = (item["p"] as? JsonObject).orEmpty()
            if (legacy) {
                p = p.mapValues { (key, value) ->
                    if (key in REFERENCE_FIELDS && value is JsonArray) {
                        JsonArray(value.map { JsonPrimitive(Ids.fromLegacy(it.jsonPrimitive.content)) })
                    } else {
                        value
                    }
                }
            }
            if (kind == "Tombstone") {
                val dead = (p["dloid"] as? JsonPrimitive)?.contentOrNull ?: continue
                objects.remove(if (legacy) Ids.fromLegacy(dead) else dead)
                continue
            }
            if (kind !in KEPT_KINDS) continue // settings, mail-to-Things commands
            val action = (item["t"] as? JsonPrimitive)?.intOrNull
            if (action == 2) {
                objects.remove(id)
                continue
            }
            val existing = objects[id]
            val base = if (action == 0 || existing == null) CloudObject(kind) else existing
            val note = if ("nt" in p) applyNote(base.note, p["nt"]!!) else base.note
            val fields = if (p.keys.any { it in KEPT_FIELDS }) base.fields + p.filterKeys { it in KEPT_FIELDS } else base.fields
            objects[id] = base.copy(fields = fields, note = note)
        }
    }
}

private val XML_NOTE = Regex("^<note[^>]*>(.*)</note>$", RegexOption.DOT_MATCHES_ALL)

/**
 * Notes after change [nt]: null clears them; old ones are plain (or XML-wrapped) text; current
 * ones are {t: 1, v: text} or {t: 2, ps: [{p: position, l: length, r: replacement}]}, with
 * positions counted in characters (code points).
 */
fun applyNote(current: String, nt: JsonElement): String = when (nt) {
    is JsonNull -> ""
    is JsonPrimitive -> nt.content.let { XML_NOTE.matchEntire(it)?.groupValues?.get(1) ?: it }
    is JsonObject -> when ((nt["t"] as? JsonPrimitive)?.intOrNull) {
        1 -> (nt["v"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        2 -> {
            var text = current.codePoints().toArray()
            for (patch in (nt["ps"] as? JsonArray).orEmpty()) {
                val ps = patch as? JsonObject ?: continue
                val position = ((ps["p"] as? JsonPrimitive)?.intOrNull ?: 0).coerceIn(0, text.size)
                val end = (position + ((ps["l"] as? JsonPrimitive)?.intOrNull ?: 0)).coerceIn(position, text.size)
                val replacement = (ps["r"] as? JsonPrimitive)?.contentOrNull.orEmpty().codePoints().toArray()
                text = text.copyOfRange(0, position) + replacement + text.copyOfRange(end, text.size)
            }
            String(text, 0, text.size)
        }
        else -> current
    }
    else -> current
}
