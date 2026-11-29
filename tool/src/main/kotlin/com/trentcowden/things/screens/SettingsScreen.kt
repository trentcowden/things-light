package com.trentcowden.things.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.trentcowden.things.BuildConfig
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
        @Suppress("UNUSED_VARIABLE")
        val version by viewModel.version.collectAsState()
        val view by Sync.view.collectAsState()
        val download by Sync.download.collectAsState()
        ScreenScaffold {
            BackTopBar(title = "Settings", onBack = { goBack() })
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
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
            }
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
