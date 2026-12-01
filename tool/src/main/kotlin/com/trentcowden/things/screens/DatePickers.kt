package com.trentcowden.things.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.trentcowden.things.model.Change
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Picks a deadline (the next four weeks); returns YYYY-MM-DD, or "" (the trash) to remove it. */
class DeadlineScreen(
    sealedActivity: SealedLightActivity,
    /** Has one already: show the trash, which removes it. */
    private val clearable: Boolean,
) : ThingsScreen<String, PlainViewModel<String>>(sealedActivity) {

    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<String>>
    override fun createViewModel() = PlainViewModel<String>()

    @Composable
    override fun Content() {
        val today = LocalDate.now()
        ScreenScaffold {
            BackTopBar(
                title = "Deadline",
                onBack = { goBack() },
                rightButton = if (clearable) {
                    LightBarButton.LightIcon(icon = LightIcons.TRASH, onClick = { goBack("") }, contentDescription = "Remove deadline")
                } else {
                    null
                },
            )
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                for (days in 0L..27L) {
                    val date = today.plusDays(days)
                    val label = when (days) {
                        0L -> "Today"
                        1L -> "Tomorrow"
                        in 2L..6L -> date.format(DateTimeFormatter.ofPattern("EEEE", Locale.US))
                        else -> date.format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US))
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { goBack(date.toString()) }
                            .padding(vertical = 0.6f.gridUnitsAsDp()),
                    ) {
                        LightText(text = label, variant = LightTextVariant.Copy)
                        if (days in 1L..6L) LightText(text = date.format(DateTimeFormatter.ofPattern("MMM d", Locale.US)), variant = LightTextVariant.Detail, lighten = true)
                    }
                }
                ChooseDate { navigateTo(screenFactory = { MonthScreen(it) }) { day -> goBack(day) } }
            }
        }
    }
}

/** Picks when a to-do is scheduled; returns a When value (see [com.trentcowden.things.model.Change.Edit.whenValue]). */
class WhenScreen(
    sealedActivity: SealedLightActivity,
    /** Scheduled already: show the trash, which clears it back to Anytime. */
    private val clearable: Boolean,
) : ThingsScreen<String, PlainViewModel<String>>(sealedActivity) {

    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<String>>
    override fun createViewModel() = PlainViewModel<String>()

    @Composable
    override fun Content() {
        val today = LocalDate.now()
        ScreenScaffold {
            BackTopBar(
                title = "When",
                onBack = { goBack() },
                rightButton = if (clearable) {
                    LightBarButton.LightIcon(icon = LightIcons.TRASH, onClick = { goBack("anytime") }, contentDescription = "Clear date")
                } else {
                    null
                },
            )
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                Choice("Today", null) { goBack("today") }
                Choice("This Evening", null) { goBack("evening") }
                Choice("Tomorrow", today.plusDays(1).format(SHORT_DATE)) { goBack("tomorrow") }
                for (days in 2L..7L) {
                    val date = today.plusDays(days)
                    Choice(date.format(DateTimeFormatter.ofPattern("EEEE", Locale.US)), date.format(SHORT_DATE)) {
                        goBack(date.toString())
                    }
                }
                ChooseDate { navigateTo(screenFactory = { MonthScreen(it) }) { day -> goBack(day) } }
                Choice("Someday", null) { goBack("someday") }
            }
        }
    }

    @Composable
    private fun Choice(label: String, detail: String?, onClick: () -> Unit) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onClick)
                .padding(vertical = 0.6f.gridUnitsAsDp()),
        ) {
            LightText(text = label, variant = LightTextVariant.Copy)
            detail?.let { LightText(text = it, variant = LightTextVariant.Detail, lighten = true) }
        }
    }

    private companion object {
        val SHORT_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    }
}


/** "Choose a date…": any day in the next year, by month then day ([MonthScreen]). */
@Composable
private fun ChooseDate(onClick: () -> Unit) {
    LightText(
        text = "Choose a date…",
        variant = LightTextVariant.Copy,
        lighten = true,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 0.6f.gridUnitsAsDp()),
    )
}

/** The next twelve months; a month opens its days. Returns the day picked (YYYY-MM-DD). */
class MonthScreen(sealedActivity: SealedLightActivity) : ThingsScreen<String, PlainViewModel<String>>(sealedActivity) {
    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<String>>
    override fun createViewModel() = PlainViewModel<String>()

    @Composable
    override fun Content() {
        val first = YearMonth.now()
        ScreenScaffold {
            BackTopBar(title = "Month", onBack = { goBack() })
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                for (i in 0L..11L) {
                    val month = first.plusMonths(i)
                    LightText(
                        text = month.format(DateTimeFormatter.ofPattern(if (month.year == first.year) "MMMM" else "MMMM yyyy", Locale.US)),
                        variant = LightTextVariant.Copy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { navigateTo(screenFactory = { DayScreen(it, month) }) { day -> goBack(day) } }
                            .padding(vertical = 0.6f.gridUnitsAsDp()),
                    )
                }
            }
        }
    }
}

/** The days of [month] (from today, in this month). Returns the day picked (YYYY-MM-DD). */
class DayScreen(sealedActivity: SealedLightActivity, private val month: YearMonth) : ThingsScreen<String, PlainViewModel<String>>(sealedActivity) {
    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<String>>
    override fun createViewModel() = PlainViewModel<String>()

    @Composable
    override fun Content() {
        val today = LocalDate.now()
        ScreenScaffold {
            BackTopBar(title = month.format(DateTimeFormatter.ofPattern("MMMM", Locale.US)), onBack = { goBack() })
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                for (day in 1..month.lengthOfMonth()) {
                    val date = month.atDay(day)
                    if (date < today) continue
                    LightText(
                        text = date.format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)),
                        variant = LightTextVariant.Copy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { goBack(date.toString()) }
                            .padding(vertical = 0.6f.gridUnitsAsDp()),
                    )
                }
            }
        }
    }
}

/**
 * Picks a reminder's time: the hour, then the minutes ([MinuteScreen]). Returns seconds after
 * midnight, or [Change.NO_REMINDER] (the trash) to remove it. Opens at [current]'s hour, else 9 AM.
 */
class ReminderScreen(
    sealedActivity: SealedLightActivity,
    /** The reminder it has, if any (seconds after midnight): shows the trash, which removes it. */
    private val current: Int?,
) : ThingsScreen<Int, PlainViewModel<Int>>(sealedActivity) {

    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<Int>>
    override fun createViewModel() = PlainViewModel<Int>()

    @Composable
    override fun Content() {
        val (scroll, scrollHere) = rememberScrollToSelected()
        val openAt = current?.let { it / 3600 } ?: 9
        ScreenScaffold {
            BackTopBar(
                title = "Reminder",
                onBack = { goBack() },
                rightButton = if (current != null) {
                    LightBarButton.LightIcon(icon = LightIcons.TRASH, onClick = { goBack(Change.NO_REMINDER) }, contentDescription = "Remove reminder")
                } else {
                    null
                },
            )
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp()), scrollState = scroll) {
                for (hour in 0..23) {
                    LightText(
                        text = LocalTime.of(hour, 0).format(HOUR),
                        variant = LightTextVariant.Copy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (hour == openAt) scrollHere else Modifier)
                            .lightClickable { navigateTo(screenFactory = { MinuteScreen(it, hour) }) { seconds -> goBack(seconds) } }
                            .padding(vertical = 0.6f.gridUnitsAsDp()),
                    )
                }
            }
        }
    }

    private companion object {
        val HOUR: DateTimeFormatter = DateTimeFormatter.ofPattern("h a", Locale.US)
    }
}

/** The minutes of [hour], five at a time. Returns seconds after midnight. */
class MinuteScreen(sealedActivity: SealedLightActivity, private val hour: Int) : ThingsScreen<Int, PlainViewModel<Int>>(sealedActivity) {
    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<Int>>
    override fun createViewModel() = PlainViewModel<Int>()

    @Composable
    override fun Content() {
        ScreenScaffold {
            BackTopBar(title = LocalTime.of(hour, 0).format(DateTimeFormatter.ofPattern("h a", Locale.US)), onBack = { goBack() })
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                for (minute in 0..55 step 5) {
                    val seconds = hour * 3600 + minute * 60
                    LightText(
                        text = reminderLabel(seconds),
                        variant = LightTextVariant.Copy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { goBack(seconds) }
                            .padding(vertical = 0.6f.gridUnitsAsDp()),
                    )
                }
            }
        }
    }
}
