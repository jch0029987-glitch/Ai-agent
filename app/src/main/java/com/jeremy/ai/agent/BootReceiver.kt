package com.jeremy.ai.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class BootReceiver : BroadcastReceiver() {

    companion object {
        const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Log.i(TAG, "Device boot or package update detected. Restoring agent schedules...")

            try {
                val alertToken = GitHubTokenStore.getAlertBotToken(context)
                    .ifBlank { runCatching { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("") }
                val alertChatId = GitHubTokenStore.getAlertChatId(context)

                if (alertToken.isBlank()) {
                    Log.w(TAG, "Telegram bot token missing during boot restoration.")
                } else {
                    restorePendingAlarms(context, alertToken)
                }

                restoreGitHubActionsPoll(context, alertChatId, alertToken)
            } catch (e: Exception) {
                Log.e(TAG, "Critical error during BootReceiver execution: ${e.localizedMessage}", e)
            }
        }
    }

    private fun restoreGitHubActionsPoll(context: Context, chatId: Long, botToken: String) {
        val watchedRepos = GitHubTokenStore.getWatchedRepos(context)
        if (watchedRepos.isEmpty()) {
            Log.i(TAG, "No watched GitHub repos configured; skipping poll restore.")
            return
        }

        if (chatId == 0L || botToken.isBlank()) {
            Log.w(TAG, "Missing alert chatId or botToken for GitHub Actions poll restore.")
            return
        }

        AlarmReceiver.scheduleGitHubPoll(
            context = context,
            chatId = chatId,
            botToken = botToken
        )
        Log.i(TAG, "Restored GitHub Actions polling for ${watchedRepos.size} repo(s) in chat $chatId.")
    }

    private fun restorePendingAlarms(context: Context, botToken: String) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        // Query persistent storage here when one-shot task persistence is added
        val pendingTasks = emptyList<ScheduledTask>()

        for (task in pendingTasks) {
            if (task.executeAtTimestamp <= System.currentTimeMillis()) continue

            val intent = Intent(context, AlarmReceiver::class.java).apply {
                putExtra("chat_id", task.chatId)
                putExtra("prompt", task.prompt)
                putExtra("bot_token", botToken)
            }

            val pendingIntent = PendingIntent.getBroadcast(
                context,
                (task.chatId + task.executeAtTimestamp).toInt(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, task.executeAtTimestamp, pendingIntent)
                } else {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        task.executeAtTimestamp,
                        pendingIntent
                    )
                }
                Log.i(TAG, "Successfully restored exact alarm for chat ${task.chatId} at ${task.executeAtTimestamp}")
            } catch (e: SecurityException) {
                Log.e(TAG, "SecurityException while restoring exact alarm: ${e.localizedMessage}")
            }
        }
    }
}
