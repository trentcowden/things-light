package com.trentcowden.things.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.trentcowden.things.BuildConfig
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.notify.Notices
import com.trentcowden.things.notify.todayStarLabel
import com.trentcowden.things.notify.todayStarChoices
import com.trentcowden.things.storage.ConfigStore
import com.trentcowden.things.sync.Sync
import com.trentcowden.things.sync.formatAge
import com.trentcowden.things.sync.homeProject
import com.trentcowden.things.sync.ThingsList
import com.trentcowden.things.sync.settingsStatus
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.Duration
import java.time.Instant

class SettingsViewModel : com.thelightphone.sdk.LightViewModel<Unit>() {
    /** Bumped when a setting changes, so the screen re-reads ConfigStore. */
    val version = MutableStateFlow(0)
}

class SettingsScreen(sealedActivity: SealedLightActivity) : ThingsScreen<Unit, SettingsViewModel>(sealedActivity) {
    override val viewModelClass = SettingsViewModel::class.java
    override fun createViewModel() = SettingsViewModel()

    @Composable
    override fun Content() {
        val version by viewModel.version.collectAsState()
        val view by Sync.view.collectAsState()
        val download by Sync.download.collectAsState()
        ScreenScaffold {
            BackTopBar(title = "Settings", onBack = { goBack() })
            // Keyed on version: ConfigStore isn't observable, so this redraws the rows when a setting changes.
            key(version) { LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                // Things Cloud sign-in: the same email and password as Things on the Mac or iPhone.
                Action("Things account", ConfigStore.email ?: "Not set · tap to enter") {
                    edit(EditorRequest("Things Cloud email", ConfigStore.email.orEmpty(), autoCapitalize = false, submitLabel = "SAVE")) {
                        if (it.isNotBlank() && it.trim() != ConfigStore.email) {
                            ConfigStore.setEmail(it)
                            Sync.accountChanged()
                        }
                    }
                }
                Action("Password", if (ConfigStore.account != null) "Saved · tap to replace" else "Not set · tap to enter") {
                    edit(EditorRequest("Things Cloud password", "", autoCapitalize = false, submitLabel = "SAVE")) {
                        if (it.isNotEmpty()) {
                            ConfigStore.setPassword(it)
                            Sync.accountChanged()
                        }
                    }
                }
                val home = homeProject(view.cached?.snapshot, ConfigStore.homeProject)
                val startIn = ThingsList.of(ConfigStore.homeProject)?.title ?: home?.title?.trim() ?: "First project"
                Action("Start in", startIn) {
                    navigateTo(screenFactory = { ProjectPickerScreen(it, "Start in", ThingsList.of(ConfigStore.homeProject)?.key ?: home?.uuid) }) { uuid ->
                        ConfigStore.setHomeProject(uuid)
                        viewModel.version.value++
                    }
                }
                // The home screen's * while Today has to-dos: on or off, and which projects and areas count.
                Action("Home screen *", if (ConfigStore.todayStar) "On while Today has to-dos" else "Off") {
                    ConfigStore.setTodayStar(!ConfigStore.todayStar)
                    Notices.refresh()
                    viewModel.version.value++
                }
                if (ConfigStore.todayStar) {
                    Action("Counts for *", todayStarLabel(view.cached?.snapshot ?: Snapshot(), ConfigStore.todayStarLists)) {
                        navigateTo(screenFactory = { TodayStarPickerScreen(it, ConfigStore.todayStarLists) }) { picked ->
                            ConfigStore.setTodayStarLists(picked)
                            Notices.refresh()
                            viewModel.version.value++
                        }
                    }
                }
                val tagCount = view.overlaid.tags.size
                Action("Tags", if (tagCount == 1) "1 tag · add, rename or delete" else "$tagCount tags · add, rename or delete") {
                    navigateTo(screenFactory = { TagsScreen(it) })
                }
                val now = Instant.now()
                view.cached?.let { Info("Last synced", formatAge(Duration.ofMillis(now.toEpochMilli() - it.fetchedAt)) + " ago") }
                settingsStatus(view, download)?.let { Info("Status", it) }
                LightText(
                    text = "Version ${BuildConfig.VERSION_NAME}",
                    variant = LightTextVariant.Fine,
                    modifier = Modifier.padding(vertical = 1f.gridUnitsAsDp()),
                )
            } }
        }
    }

    private fun edit(request: EditorRequest, save: (String) -> Unit) {
        navigateTo(screenFactory = { TextEditorScreen(it, request) }) { value ->
            save(value)
            viewModel.version.value++
            Sync.changed()
        }
    }

    @Composable
    private fun Info(label: String, value: String) {
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 0.75f.gridUnitsAsDp())) {
            LightText(text = label, variant = LightTextVariant.Detail, lighten = true)
            LightText(text = value, variant = LightTextVariant.Copy)
        }
    }

    @Composable
    private fun Action(label: String, detail: String, onClick: () -> Unit) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onClick)
                .padding(vertical = 0.75f.gridUnitsAsDp()),
        ) {
            LightText(text = label, variant = LightTextVariant.Heading)
            LightText(text = detail, variant = LightTextVariant.Detail)
        }
    }
}

class TodayStarPickerViewModel : LightViewModel<Set<String>>() {
    /** The projects and areas ticked so far (null until the screen first sets it). */
    val picked = MutableStateFlow<Set<String>?>(null)
}

/**
 * Which projects and areas' Today to-dos show the home screen's *: tap one to tick it, then
 * DONE (back cancels). An area covers its projects. None ticked: all of them count.
 */
class TodayStarPickerScreen(
    sealedActivity: SealedLightActivity,
    private val initial: Set<String>,
) : ThingsScreen<Set<String>, TodayStarPickerViewModel>(sealedActivity) {
    override val viewModelClass = TodayStarPickerViewModel::class.java
    override fun createViewModel() = TodayStarPickerViewModel().also { it.picked.value = initial }

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val picked by viewModel.picked.collectAsState()
        val chosen = picked.orEmpty()
        val choices = todayStarChoices(view.cached?.snapshot ?: Snapshot())
        ScreenScaffold {
            BackTopBar(
                title = "Counts for *",
                onBack = { goBack() },
                // Projects and areas deleted in Things meanwhile are dropped.
                rightButton = LightBarButton.Text(text = "DONE", onClick = { goBack(choices.map { it.uuid }.filterTo(LinkedHashSet()) { it in chosen }) }),
            )
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                LightText(
                    text = if (chosen.isEmpty()) "None ticked: every to-do in Today counts." else "Only to-dos in these count.",
                    variant = LightTextVariant.Detail,
                    lighten = true,
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )
                choices.forEach { c ->
                    val on = c.uuid in chosen
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .lightClickable { viewModel.picked.value = if (on) chosen - c.uuid else chosen + c.uuid }
                            .padding(top = if (c.isArea) 0.75f.gridUnitsAsDp() else 0f.gridUnitsAsDp()),
                    ) {
                        val indent = if (c.inArea) INDENT else 0f
                        Box(
                            modifier = Modifier.width((CHECK + indent).gridUnitsAsDp()).fillMaxHeight().padding(start = indent.gridUnitsAsDp(), top = 0.95f.gridUnitsAsDp()),
                            contentAlignment = Alignment.TopStart,
                        ) {
                            LightIcon(icon = if (on) LightIcons.SELECT_ON else LightIcons.SELECT_OFF, size = 1f, contentDescription = if (on) "Counts" else "Doesn't count")
                        }
                        LightText(
                            text = c.title,
                            variant = if (c.isArea) LightTextVariant.Heading else LightTextVariant.Copy,
                            modifier = Modifier.weight(1f).padding(vertical = 0.6f.gridUnitsAsDp()),
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val CHECK = 2.2f
        const val INDENT = 1.5f
    }
}

/** Changes Things Cloud refused (e.g. their to-do was deleted elsewhere), with why. */
class ProblemsScreen(sealedActivity: SealedLightActivity) :
    ThingsScreen<Unit, PlainViewModel<Unit>>(sealedActivity) {

    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<Unit>>
    override fun createViewModel() = PlainViewModel<Unit>()

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val failures = view.overlaid.failures
        ScreenScaffold {
            BackTopBar(title = "Problems", onBack = { goBack() })
            if (failures.isEmpty()) {
                CenteredMessage("No problems.")
                return@ScreenScaffold
            }
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 2f.gridUnitsAsDp())) {
                failures.forEach { f ->
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 0.75f.gridUnitsAsDp())) {
                        LightText(text = f.description, variant = LightTextVariant.Copy)
                        LightText(text = f.error, variant = LightTextVariant.Detail, lighten = true)
                        LightText(
                            text = "Dismiss",
                            variant = LightTextVariant.Detail,
                            underline = true,
                            modifier = Modifier
                                .lightClickable { Sync.engine.dismiss(f.id) }
                                .padding(top = 0.4f.gridUnitsAsDp()),
                        )
                    }
                }
            }
        }
    }
}
