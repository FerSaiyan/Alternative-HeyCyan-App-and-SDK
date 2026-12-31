package com.fersaiyan.cyanbridge.plugins.errandbrain

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayPriority
import com.fersaiyan.cyanbridge.shared.display.GlassesDisplay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Remind Me (formerly Errand Brain; ids and preference files keep the old name). Its list is filled from glasses
 * questions only (the SMART `[remind]` tag, PluginVoiceCommands): no listening service, no microphone of its own, no
 * cloud call. One process-wide store, so the screen, the voice path and the alarm receiver never overwrite each other.
 */
object RemindMe {
    private const val TAG = "RemindMe"
    private val store = ErrandBrainStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun loaded(context: Context): ErrandBrainStore = store.apply { load(context.applicationContext) }

    private fun maxHistory(context: Context) = ErrandBrainPreferences.getMaxHistory(context)

    /**
     * A task the SMART decision wrote ("Call Ana in 1 hour"): a reminder when it names a relative time and reminders
     * are on ([ErrandBrainSpokenTask]), else a task. Returns what was stored, or null when nothing was left to store.
     */
    fun addSpokenTask(context: Context, task: String, nowMs: Long = System.currentTimeMillis()): Added? {
        val reminder = ErrandBrainSpokenTask.reminderOf(task, nowMs)
            ?.takeIf { ErrandBrainPreferences.isReminderEnabled(context) }
        if (reminder != null) {
            addReminder(context, reminder.title, reminder.atMs, nowMs)
            return Added.Reminder(reminder.title, reminder.atMs)
        }
        val title = ErrandBrainSpokenTask.cleanTitle(task) ?: return null
        addTask(context, title, nowMs)
        return Added.Task(title)
    }

    sealed interface Added {
        data class Task(val title: String) : Added
        data class Reminder(val title: String, val atMs: Long) : Added
    }

    fun addTask(context: Context, title: String, nowMs: Long = System.currentTimeMillis()) {
        val s = loaded(context)
        s.addTask(
            TaskEntry(
                id = UUID.randomUUID().toString(),
                timestampMs = nowMs,
                title = title,
                description = "",
                isCompleted = false,
                priority = priorityOf(ErrandBrainPreferences.getDefaultPriority(context)),
                dueDate = null,
                category = ErrandBrainPreferences.getDefaultCategory(context),
            ),
            maxHistory(context),
        )
        s.persist(context, maxHistory(context))
        showOnGlasses("Task added", title)
    }

    fun addReminder(context: Context, title: String, atMs: Long, nowMs: Long = System.currentTimeMillis()) {
        val reminder = ReminderEntry(UUID.randomUUID().toString(), nowMs, title, "", atMs, isTriggered = false)
        val s = loaded(context)
        s.addReminder(reminder, maxHistory(context))
        s.persist(context, maxHistory(context))
        ErrandBrainReminderScheduler.schedule(context, reminder)
        showOnGlasses("Reminder set", title)
    }

    fun tasks(context: Context): List<TaskEntry> = loaded(context).getTasks(maxHistory(context))

    fun reminders(context: Context): List<ReminderEntry> = loaded(context).getReminders(maxHistory(context))

    fun setTaskCompleted(context: Context, taskId: String, completed: Boolean) {
        loaded(context).apply { setTaskCompleted(taskId, completed); persist(context, maxHistory(context)) }
    }

    fun deleteTask(context: Context, taskId: String) {
        loaded(context).apply { deleteTask(taskId); persist(context, maxHistory(context)) }
    }

    fun deleteReminder(context: Context, reminderId: String) {
        val s = loaded(context)
        s.deleteReminder(reminderId)?.let { ErrandBrainReminderScheduler.cancel(context, it) }
        s.persist(context, maxHistory(context))
    }

    fun clear(context: Context) {
        reminders(context).filter { !it.isTriggered }.forEach { ErrandBrainReminderScheduler.cancel(context, it) }
        loaded(context).clear(context)
    }

    /** A reminder fired: mark it, show the notification and say it on the glasses. */
    internal fun onReminderDue(context: Context, reminderId: String, title: String, description: String) {
        loaded(context).apply { markReminderTriggered(reminderId); persist(context, maxHistory(context)) }
        ErrandBrainNotificationHelper.showReminder(context, reminderId, title, description)
        showOnGlasses(context.getString(com.fersaiyan.cyanbridge.R.string.plugin_remind_me_name), title)
        com.fersaiyan.cyanbridge.plugins.PluginSpeech.speak(context, context.getString(com.fersaiyan.cyanbridge.R.string.plugin_remind_me_spoken_reminder, title))
    }

    /** After a reboot or an app update the system has dropped the alarms: schedule the pending ones again. */
    fun rescheduleAll(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val pending = reminders(context).filter { !it.isTriggered }
        pending.forEach { reminder ->
            // A reminder that came due while the phone was off still fires, a moment from now.
            ErrandBrainReminderScheduler.schedule(context, reminder.copy(reminderTime = maxOf(reminder.reminderTime, nowMs + 5_000L)))
        }
        Log.i(TAG, "Rescheduled ${pending.size} reminders")
    }

    private fun showOnGlasses(title: String, text: String) {
        scope.launch { GlassesBridge.display.show("reminder", DisplayContent.Card(title, text), DisplayPriority.ALERT, GlassesDisplay.ALERT_MS) }
    }

    private fun priorityOf(name: String): TaskPriority =
        runCatching { TaskPriority.valueOf(name.uppercase(Locale.ROOT)) }.getOrDefault(TaskPriority.MEDIUM)
}

/** Puts the pending reminders back after a reboot or an app update. */
class RemindMeRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        runCatching { RemindMe.rescheduleAll(context) }.onFailure { Log.w("RemindMe", "Reschedule failed", it) }
    }
}

/** Keeps a receiver's process alive long enough for the spoken reminder ([BroadcastReceiver.goAsync]). */
internal fun BroadcastReceiver.holdFor(ms: Long) {
    val pending = goAsync()
    Handler(Looper.getMainLooper()).postDelayed({ pending.finish() }, ms)
}
