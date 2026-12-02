package com.trentcowden.things.notify

import android.annotation.SuppressLint
import com.thelightphone.sdk.LightAlert
import com.thelightphone.sdk.LightNotifications
import com.trentcowden.things.storage.ConfigStore
import com.trentcowden.things.storage.VersionedJsonFile
import com.trentcowden.things.sync.SyncView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.io.File
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * What the tool shows outside itself, kept in step with what it shows inside:
 * - the home screen's * next to the tool, while Today has to-dos (a notification, posted when
 *   Today fills and cancelled when it empties); it can be turned off, or limited to some
 *   projects and areas, in Settings;
 * - each to-do's Things reminder, as a Light alert, which brings the tool forward at that time
 *   and shows the reminder ([due]) until it's dismissed.
 *
 * Updated whenever what's shown changes (a sync, a change on the phone) and when an alert
 * arrives. The * goes stale while the tool isn't running: it's as of the last time it ran.
 */
object Notices {
    // A screen's (so, the activity's): replaced by each screen that shows (see attach), so it's never a stale one.
    @SuppressLint("StaticFieldLeak")
    @Volatile
    private lateinit var notifications: LightNotifications
    private lateinit var file: VersionedJsonFile<Stored>
    private lateinit var view: StateFlow<SyncView>

    /** Scheduled reminders, by to-do id. */
    @Serializable
    private data class Stored(val reminders: Map<String, Reminder> = emptyMap())

    private var recorded: Map<String, Reminder> = emptyMap()

    /** Whether the * notification is up, as far as this process knows (null: not posted or cancelled yet). */
    private var badge: Boolean? = null

    /** Alerts delivered to this process, to dismiss through. */
    private val alerts = ConcurrentHashMap<String, LightAlert>()
    private val arrivals = MutableStateFlow(0)

    private val _due = MutableStateFlow<List<Reminder>>(emptyList())

    /** Reminders that have gone off and haven't been dismissed. */
    val due: StateFlow<List<Reminder>> = _due.asStateFlow()

    fun init(filesDir: File, notifications: LightNotifications, view: StateFlow<SyncView>, scope: CoroutineScope) {
        this.notifications = notifications
        this.view = view
        file = VersionedJsonFile(File(filesDir, "reminders.json"), Stored.serializer(), 1)
        recorded = file.read()?.reminders.orEmpty()
        scope.launch {
            combine(view, arrivals) { v, _ -> v }.collect { update(it) }
        }
    }

    /** The showing screen's [LightNotifications], in place of the last one's. */
    fun attach(notifications: LightNotifications) {
        this.notifications = notifications
    }

    /** Whether notifications may be posted (true before [init]: nothing to ask for yet). */
    fun canPostNotifications(): Boolean = !::notifications.isInitialized || notifications.canPostNotifications()

    /** From the entry point, when a reminder goes off (maybe before any screen has started). */
    fun arrived(alert: LightAlert) {
        alerts[alert.id] = alert
        arrivals.value++
    }

    /** A setting for the * changed: show or clear it to match. */
    fun refresh() {
        arrivals.value++
    }

    /** The user has seen reminder [id]: clear it, so LightOS stops bringing the tool back. */
    fun dismiss(id: String) {
        alerts.remove(id)?.dismiss()
        notifications.cancel(id)
        arrivals.value++
    }

    @Synchronized
    private fun update(v: SyncView) {
        // No account state (not signed in yet, or it just changed): nothing to go on.
        if (v.cached == null) return
        val items = v.overlaid.items
        val snapshot = v.cached.snapshot
        val counted = todayStarLists(snapshot, ConfigStore.todayStarLists)
        val projectAreas = snapshot.projects.associate { it.uuid to it.area }
        showBadge(ConfigStore.todayStar && todayHasTodos(items, counted, projectAreas))

        val now = System.currentTimeMillis()
        val plan = reconcileReminders(
            wanted = plannedReminders(items, now, ZoneId.systemDefault()),
            recorded = recorded,
            armed = notifications.scheduledAlertIds.value,
            open = items.filterNot { it.done }.mapTo(HashSet()) { it.key },
            now = now,
        )
        plan.cancel.forEach { id ->
            alerts.remove(id)
            notifications.cancel(id)
        }
        val scheduled = plan.schedule.filter { r ->
            runCatching { notifications.schedule(r.id, r.at, r.title, r.text) }
                .onFailure { NoticeLog.warn("Couldn't schedule the reminder for ${r.id}", it) }
                .isSuccess
        }.mapTo(HashSet()) { it.id }
        val failed = plan.schedule.map { it.id }.filterNot { it in scheduled }
        val next = plan.record - failed.toSet()
        if (next != recorded) {
            recorded = next
            file.write(Stored(next))
        }
        _due.value = dueReminders(recorded, notifications.scheduledAlertIds.value, now)
    }

    // Posting is guarded by canPostNotifications(); without the grant, it's tried again next time.
    @SuppressLint("MissingPermission")
    private fun showBadge(show: Boolean) {
        if (show == badge) return
        if (!show) {
            notifications.cancel()
            badge = false
        } else if (notifications.canPostNotifications()) {
            notifications.post("Things", "You have to-dos in Today")
            badge = true
        }
    }
}

/** Logging that also works in plain JVM unit tests (where android.util.Log is a stub). */
private object NoticeLog {
    fun warn(message: String, e: Throwable? = null) {
        runCatching { android.util.Log.w("ThingsNotices", message, e) }
    }
}
