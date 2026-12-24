package com.vishnya.listochek.ui

import android.text.format.DateFormat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.os.ConfigurationCompat
import com.vishnya.listochek.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

private val utc = TimeZone.getTimeZone("UTC")

// A picker day encodes a calendar date at UTC midnight, independently of the device time zone.
internal fun pickerToday(zone: TimeZone = TimeZone.getDefault(), now: Long = System.currentTimeMillis()): Long {
    val local = GregorianCalendar(zone).apply { timeInMillis = now }
    return GregorianCalendar(utc).apply {
        clear()
        set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis
}

private fun pickerCalendar(day: Long) = GregorianCalendar(utc).apply { timeInMillis = day }

internal fun shiftPickerDay(day: Long, field: Int, amount: Int): Long =
    pickerCalendar(day).apply { add(field, amount) }.timeInMillis

internal fun pickerDayStart(day: Long, nextDay: Boolean = false, zone: TimeZone = TimeZone.getDefault()): Long {
    val date = pickerCalendar(if (nextDay) shiftPickerDay(day, Calendar.DAY_OF_MONTH, 1) else day)
    return GregorianCalendar(zone).apply {
        clear()
        set(date.get(Calendar.YEAR), date.get(Calendar.MONTH), date.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis
}

internal data class HistoryPeriod(val start: Long, val end: Long) {
    val days: Int get() = dayNumber(end) - dayNumber(start) + 1

    fun startingAt(day: Long, today: Long) = HistoryPeriodPreset.Month.fromStart(day, today)

    private fun dayNumber(day: Long): Int = pickerCalendar(day).run {
        val previousYears = get(Calendar.YEAR) - 1
        previousYears * 365 + previousYears / 4 - previousYears / 100 + previousYears / 400 +
            get(Calendar.DAY_OF_YEAR)
    }
}

internal enum class HistoryPeriodPreset(val label: Int, private val field: Int, private val offset: Int) {
    Week(R.string.history_period_week, Calendar.DAY_OF_MONTH, -6),
    Month(R.string.history_period_month, Calendar.MONTH, -1),
    Year(R.string.history_period_year, Calendar.YEAR, -1);

    fun fromStart(start: Long, today: Long) =
        HistoryPeriod(start, shiftPickerDay(start, field, -offset).coerceAtMost(today))

    fun endingAt(today: Long) = HistoryPeriod(shiftPickerDay(today, field, offset), today)
}

@Composable
internal fun compactHistoryDate(time: Long, pickerDate: Boolean = false): String {
    val locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.getDefault()
    val formatter = remember(locale, pickerDate) {
        SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "yMMdd"), locale).apply {
            if (pickerDate) timeZone = utc
        }
    }
    return formatter.format(Date(time))
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun HistoryPeriodDialog(
    today: Long, earliest: Long?, period: HistoryPeriod, preset: HistoryPeriodPreset?, enabled: Boolean,
    onChange: (HistoryPeriod, HistoryPeriodPreset?) -> Unit, close: () -> Unit, submit: () -> Unit,
) {
    var editingStart by rememberSaveable { mutableStateOf<Boolean?>(null) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.history_period_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    HistoryPeriodPreset.entries.forEach { option ->
                        FilterChip(preset == option, { onChange(option.fromStart(period.start, today), option) },
                            { Text(stringResource(option.label)) }, enabled = enabled)
                    }
                }
                OutlinedButton(
                    onClick = {
                        earliest?.let { onChange(HistoryPeriod(it, today), null) }
                    },
                    enabled = enabled && earliest != null && earliest <= today,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.history_from_start)) }
                OutlinedButton(onClick = { editingStart = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                    DateField(R.string.history_start, period.start)
                }
                OutlinedButton(onClick = { editingStart = false }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                    DateField(R.string.history_end, period.end)
                }
                Text(pluralStringResource(R.plurals.history_period_days, period.days, period.days),
                    style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.history_period_inclusive))
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = enabled) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(onClick = submit, enabled = enabled) { Text(stringResource(R.string.history_confirm_delete)) }
        },
    )
    editingStart?.let { start ->
        val allowed = remember(start, period.start, today) {
            object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) =
                    utcTimeMillis <= today && (start || utcTimeMillis >= period.start)
            }
        }
        val picker = rememberDatePickerState(
            initialSelectedDateMillis = if (start) period.start else period.end,
            initialDisplayMode = DisplayMode.Input,
            selectableDates = allowed,
        )
        val day = picker.selectedDateMillis
        AlertDialog(
            onDismissRequest = { editingStart = null },
            title = { Text(stringResource(if (start) R.string.history_start else R.string.history_end)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DatePicker(picker, title = null, headline = null)
                }
            },
            dismissButton = {
                TextButton(onClick = { editingStart = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(enabled = day != null && allowed.isSelectableDate(day), onClick = {
                    val value = requireNotNull(day)
                    onChange(if (start) period.startingAt(value, today) else period.copy(end = value), null)
                    editingStart = null
                }) { Text(stringResource(R.string.history_period_select_date)) }
            },
        )
    }
}

@Composable
private fun DateField(label: Int, date: Long) {
    Column {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
        Text(compactHistoryDate(date, pickerDate = true), style = MaterialTheme.typography.bodyLarge)
    }
}
