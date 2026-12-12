package com.gw7.netbridge.reminders

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchPage
import com.gw7.netbridge.ui.WatchPanel
import java.text.DateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date

class RemindersActivity : ComponentActivity() {
    private val reminders by lazy { SyncedRemindersStore.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { NetBridgeWearTheme { Screen() } }
    }

    @Composable
    private fun Screen() {
        val entries by reminders.items.collectAsState()
        val dayFormat = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
        val timeFormat = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
        WatchPage {
            item { WatchHeading(stringResource(R.string.wear_reminders), pageTitle = true) }
            if (entries.isEmpty()) {
                item {
                    WatchDetail(stringResource(if (reminders.isReadable) R.string.wear_reminders_empty
                        else R.string.wear_reminders_error), centered = true)
                }
            }
            items(entries.size) { index ->
                val reminder = entries[index]
                val due = reminder.dueDay?.let { runCatching { LocalDate.parse(it).format(dayFormat) }.getOrNull() }
                    ?: reminder.dueAtMs?.let { timeFormat.format(Date(it)) }
                WatchPanel {
                    Text(reminder.title, style = MaterialTheme.typography.body1, fontWeight = FontWeight.Medium)
                    Text(
                        stringResource(if (reminder.isCompleted) R.string.wear_reminders_done
                            else R.string.wear_reminders_pending),
                        style = MaterialTheme.typography.caption1,
                        color = if (reminder.isCompleted) MaterialTheme.colors.primary else MaterialTheme.colors.secondary
                    )
                    if (due != null) Text(due, style = MaterialTheme.typography.caption1,
                        color = MaterialTheme.colors.onSurfaceVariant)
                }
            }
        }
    }
}
