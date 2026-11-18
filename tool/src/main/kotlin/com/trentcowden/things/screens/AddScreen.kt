package com.trentcowden.things.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightTextInputEditor
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.trentcowden.things.model.ListRef
import com.trentcowden.things.sync.Sync

/** New to-do: type a title, SAVE. It's filed in [project] (the one on screen), else Today if [today], else the Inbox. */
class AddScreen(
    sealedActivity: SealedLightActivity,
    private val project: ListRef?,
    private val today: Boolean = false,
) : SimpleLightScreen<Unit>(sealedActivity) {

    @Composable
    override fun Content() {
        val keyboardOptionsFlow = rememberKeyboardOptions()
        val text = rememberTextFieldState()
        val themeColors by LightThemeController.colors.collectAsState()
        LightTheme(colors = themeColors) {
            LightTextInputEditor(
                title = "New To-Do · ${project?.title ?: if (today) "Today" else "Inbox"}",
                state = text,
                keyboardOptionsFlow = keyboardOptionsFlow,
                onSubmit = ::save,
                onBack = { goBack() },
                modifier = Modifier.background(LightThemeTokens.colors.background),
                submitLabel = "SAVE",
                // Multi-line and scrolling, like the notes editor, so a long title stays readable.
                singleLine = false,
                inputVariant = LightTextVariant.Paragraph,
                initialCaps = true,
            )
        }
    }

    private fun save(text: CharSequence) {
        val title = oneLine(text.toString())
        if (title.isEmpty()) return
        Sync.engine.add(title.take(500), today = today, list = project)
        Sync.changed()
        goBack()
    }
}
