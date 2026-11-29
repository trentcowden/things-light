package com.trentcowden.things.screens

import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextInputEditor
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarButton
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.trentcowden.things.notify.Notices
import com.trentcowden.things.sync.Sync

/**
 * Common wiring for this tool's screens: sets up sync (there's no Application
 * class in a Light tool) and refreshes whenever a screen shows, which includes
 * coming back to the tool. Polling stops when the tool is paused.
 */
abstract class ThingsScreen<R, VM : LightViewModel<R>>(sealedActivity: SealedLightActivity) :
    LightScreen<R, VM>(sealedActivity) {

    override fun willShow() {
        super.willShow()
        Sync.init(lightContext.filesDir, lightContext.notifications)
        Notices.attach(lightContext.notifications)
        Sync.screenVisible()
    }

    override fun onAppPause() {
        super.onAppPause()
        Sync.screenHidden()
    }
}

/**
 * Theme + background every screen shares (LightActivity doesn't theme screens itself), with a
 * reminder that has gone off shown over the screen. Asks once for permission to post
 * notifications (the home screen's * and reminders need it).
 */
@Composable
fun ScreenScaffold(content: @Composable ColumnScope.() -> Unit) {
    val themeColors by LightThemeController.colors.collectAsState()
    val due by Notices.due.collectAsState()
    val notificationsLauncher = rememberPermissionRequestLauncher(Manifest.permission.POST_NOTIFICATIONS)
    LaunchedEffect(notificationsLauncher) {
        if (notificationsLauncher == null || askedForNotifications || Notices.canPostNotifications()) return@LaunchedEffect
        askedForNotifications = true
        notificationsLauncher.launch()
    }
    LightTheme(colors = themeColors) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
                content = content,
            )
            due.firstOrNull()?.let { ReminderPanel(it) }
        }
    }
}

/** Asked this run of the tool: once is enough, and asking on every screen would nag. */
private var askedForNotifications = false

/** Top bar with a back arrow and a title (and optionally a button on the right): the stock Light sub-screen header. */
@Composable
fun BackTopBar(title: String, onBack: () -> Unit, rightButton: LightTopBarButton? = null) {
    LightTopBar(
        leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = onBack, contentDescription = "Back"),
        center = LightTopBarCenter.Text(title),
        rightButton = rightButton,
        modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
    )
}

/** Centered message filling the remaining space: loading / empty / error states. */
@Composable
fun ColumnScope.CenteredMessage(text: String) {
    Box(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(horizontal = 2f.gridUnitsAsDp()),
        contentAlignment = Alignment.Center,
    ) {
        LightText(text = text, variant = LightTextVariant.Copy, align = TextAlign.Center)
    }
}

data class EditorRequest(
    val title: String,
    val initialValue: String,
    /** Capitalizes the start of each sentence. */
    val autoCapitalize: Boolean = true,
    val submitLabel: String = "DONE",
    val singleLine: Boolean = true,
    val variant: LightTextVariant = LightTextVariant.Heading,
    /** Adds a trash button (bottom left), which returns [EDITOR_DELETE]. */
    val deletable: Boolean = false,
    /** Adds an X (bottom right), which closes without saving, like back. */
    val closable: Boolean = false,
)

/** A to-do title from a multi-line editor: Things titles are one line, so line breaks become spaces. */
fun oneLine(text: String): String = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")

/** What [TextEditorScreen] returns for the trash button. The keyboard can't type it, so it can't be real text. */
const val EDITOR_DELETE = "\u0000delete"


/** Full-screen Light keyboard editor; returns the entered text, [EDITOR_DELETE], or nothing on back. */
class TextEditorScreen(
    sealedActivity: SealedLightActivity,
    private val request: EditorRequest,
) : SimpleLightScreen<String>(sealedActivity) {
    @Composable
    override fun Content() {
        val keyboardOptionsFlow = rememberKeyboardOptions()
        val textState = rememberTextFieldState(request.initialValue)
        val themeColors by LightThemeController.colors.collectAsState()
        LightTheme(colors = themeColors) {
            LightTextInputEditor(
                title = request.title,
                state = textState,
                keyboardOptionsFlow = keyboardOptionsFlow,
                onSubmit = { goBack(it.toString()) },
                onBack = { goBack(null) },
                modifier = Modifier.background(LightThemeTokens.colors.background),
                submitLabel = request.submitLabel,
                singleLine = request.singleLine,
                autoCapitalize = request.autoCapitalize,
                inputVariant = request.variant,
                // [trash]  SAVE  [x]: delete, save, or close without saving.
                leftBottomBarItem = if (request.deletable) {
                    LightBarButton.LightIcon(icon = LightIcons.TRASH, onClick = { goBack(EDITOR_DELETE) }, contentDescription = "Delete")
                } else {
                    null
                },
                rightBottomBarItem = if (request.closable) {
                    LightBarButton.LightIcon(icon = LightIcons.CLOSE, onClick = { goBack(null) }, contentDescription = "Close without saving")
                } else {
                    null
                },
            )
        }
    }
}

class PlainViewModel<T> : LightViewModel<T>()
