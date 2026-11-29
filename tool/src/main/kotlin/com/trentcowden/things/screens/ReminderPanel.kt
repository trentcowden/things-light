package com.trentcowden.things.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.trentcowden.things.notify.Notices
import com.trentcowden.things.notify.Reminder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A reminder that has gone off, over whatever screen is showing: the to-do and its time.
 * OK dismisses it; until then, LightOS brings the tool back to it each time the screen turns off.
 */
@Composable
fun ReminderPanel(reminder: Reminder) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background)
            // Swallow taps, so they don't reach the screen underneath.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
        LightTopBar(
            center = LightTopBarCenter.Text("Reminder"),
            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 2f.gridUnitsAsDp()),
        ) {
            LightText(text = reminderTime(reminder.at), variant = LightTextVariant.Copy, lighten = true)
            Spacer(Modifier.height(1f.gridUnitsAsDp()))
            LightText(text = reminder.title, variant = LightTextVariant.Heading)
            if (reminder.text.isNotEmpty()) {
                Spacer(Modifier.height(0.5f.gridUnitsAsDp()))
                LightText(text = reminder.text, variant = LightTextVariant.Copy, lighten = true)
            }
        }
        LightBottomBar(items = listOf(LightBarButton.Text(text = "OK", onClick = { Notices.dismiss(reminder.id) })))
    }
}

private val TIME = DateTimeFormatter.ofPattern("h:mm a")

/** "4:30 PM". */
private fun reminderTime(at: Long): String = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(TIME)
