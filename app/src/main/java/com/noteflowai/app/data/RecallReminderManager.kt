package com.noteflowai.app.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.noteflowai.app.RecallReminderReceiver
import java.util.*

/**
 * Schedules daily recall reminder notifications.
 * Pattern: same as ScheduledRecordingManager — AlarmManager repeating daily.
 */
class RecallReminderManager(private val context: Context) {

    data class ReminderConfig(
        val hour: Int = 9,
        val minute: Int = 0,
        val enabled: Boolean = false
    )

    fun schedule(config: ReminderConfig) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, RecallReminderReceiver::class.java).apply {
            action = RecallReminderReceiver.ACTION_SHOW_REMINDER
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 1002, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, config.hour)
            set(Calendar.MINUTE, config.minute)
            set(Calendar.SECOND, 0)
            if (before(Calendar.getInstance())) add(Calendar.DAY_OF_MONTH, 1)
        }

        alarmManager.setRepeating(
            AlarmManager.RTC_WAKEUP,
            calendar.timeInMillis,
            AlarmManager.INTERVAL_DAY,
            pendingIntent
        )
    }

    fun cancel() {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, RecallReminderReceiver::class.java).apply {
            action = RecallReminderReceiver.ACTION_SHOW_REMINDER
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 1002, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pendingIntent)
    }

    /** Schedule a one-shot reminder alarm for a specific commitment due date. */
    fun scheduleCommitmentReminder(commitmentId: String, action: String, dueAtMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = dueAtMs.coerceAtLeast(System.currentTimeMillis() + 60_000L)
        val reqCode = commitmentRequestCode(commitmentId)
        val intent = Intent(context, RecallReminderReceiver::class.java).apply {
            this.action = RecallReminderReceiver.ACTION_SHOW_REMINDER
            putExtra(RecallReminderReceiver.EXTRA_COMMITMENT_ID, commitmentId)
            putExtra(RecallReminderReceiver.EXTRA_COMMITMENT_ACTION, action.take(200))
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
    }

    fun cancelCommitmentReminder(commitmentId: String) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val reqCode = commitmentRequestCode(commitmentId)
        val intent = Intent(context, RecallReminderReceiver::class.java).apply {
            this.action = RecallReminderReceiver.ACTION_SHOW_REMINDER
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pendingIntent)
    }

    private fun commitmentRequestCode(commitmentId: String): Int =
        20_000 + (commitmentId.hashCode() and 0x7FFF)
}
