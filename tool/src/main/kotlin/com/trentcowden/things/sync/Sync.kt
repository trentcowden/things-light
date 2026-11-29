package com.trentcowden.things.sync

import com.thelightphone.sdk.LightNotifications
import com.trentcowden.things.cloud.CloudClient
import com.trentcowden.things.cloud.ThingsCloud
import com.trentcowden.things.cloud.Download
import com.trentcowden.things.cloud.FileHistoryStore
import com.trentcowden.things.notify.Notices
import com.trentcowden.things.storage.ConfigStore
import com.trentcowden.things.storage.FileSyncStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * The tool's one [SyncEngine] (talking to Things Cloud), and when it runs: when a
 * screen shows (open, or back to the tool), after every change, every [REFRESH_MS]
 * while a screen is visible (to pick up changes made elsewhere), and every [POLL_MS]
 * while changes are still waiting to be sent, for up to [POLL_FOR_MS] after the last
 * change. Never in the background.
 */
object Sync {
    private const val POLL_MS = 15_000L
    private const val POLL_FOR_MS = 3 * 60_000L
    private const val REFRESH_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private var pollJob: Job? = null
    private var lastChangeAt = 0L
    @Volatile private var lastRequestAt = 0L

    lateinit var engine: SyncEngine
        private set
    private lateinit var cloud: ThingsCloud

    val view: StateFlow<SyncView> get() = engine.view

    /** Progress of a long download from Things Cloud (the first sync), else null. */
    val download: StateFlow<Download?> get() = cloud.download

    /** Called by every screen (there's no Application class in a Light tool); cheap after the first. */
    @Synchronized
    fun init(filesDir: File, notifications: LightNotifications) {
        if (::engine.isInitialized) return
        ConfigStore.init(filesDir)
        cloud = ThingsCloud(CloudClient(), FileHistoryStore(filesDir), { ConfigStore.account }, ConfigStore::setHistoryKey)
        engine = SyncEngine(cloud, FileSyncStore(filesDir))
        Notices.init(filesDir, notifications, engine.view, scope)
        scope.launch {
            // One sync at a time; requests made meanwhile collapse into one more run.
            for (r in requests) engine.sync()
        }
    }

    fun requestSync() {
        lastRequestAt = System.currentTimeMillis()
        requests.trySend(Unit)
    }

    /** After a change on the phone: send it now (and keep trying for a while if it can't go yet). */
    fun changed() {
        lastChangeAt = System.currentTimeMillis()
        requestSync()
    }

    /** The email or password changed: drop what was shown and sign in again. */
    fun accountChanged() {
        engine.forgetState()
        requestSync()
    }

    @Synchronized
    fun screenVisible() {
        requestSync()
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                delay(POLL_MS)
                val now = System.currentTimeMillis()
                val recent = now - lastChangeAt < POLL_FOR_MS
                when {
                    recent && view.value.overlaid.waiting > 0 -> requestSync()
                    // One small request when nothing changed elsewhere: cheap enough to do each minute.
                    now - lastRequestAt >= REFRESH_MS && ConfigStore.hasAccount -> requestSync()
                }
            }
        }
    }

    @Synchronized
    fun screenHidden() {
        pollJob?.cancel()
        pollJob = null
    }
}
