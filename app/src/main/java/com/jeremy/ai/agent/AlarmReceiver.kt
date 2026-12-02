package com.jeremy.ai.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.jeremy.ai.backend.AgentWorkRequest

class AlarmReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_POLL_GITHUB = "com.jeremy.ai.agent.ACTION_POLL_GITHUB"
        private const val POLL_REQUEST_CODE = 9401
        private const val DEFAULT_POLL_INTERVAL_MS = 5 * 60 * 1000L

        fun scheduleGitHubPoll(
            context: Context,
            intervalMillis: Long = DEFAULT_POLL_INTERVAL_MS,
            chatId: Long? = null,
            botToken: String? = null
        ) {
            val resolvedChatId = chatId?.takeIf { it != 0L } ?: TelegramChatContext.activeChatId ?: 0L
            val resolvedToken = botToken?.takeIf { it.isNotBlank() }
                ?: TelegramChatContext.botToken.takeIf { it.isNotBlank() }
                ?: runCatching { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("")

            if (resolvedChatId != 0L || resolvedToken.isNotBlank()) {
                GitHubTokenStore.saveAlertTarget(context, resolvedChatId, resolvedToken)
            }

            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, AlarmReceiver::class.java).apply {
                action = ACTION_POLL_GITHUB
                putExtra("interval_ms", intervalMillis)
                putExtra("chat_id", resolvedChatId)
                putExtra("bot_token", resolvedToken)
            }

            val pendingIntent = PendingIntent.getBroadcast(
                context,
                POLL_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val triggerAtMillis = System.currentTimeMillis() + intervalMillis
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                } else {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        pendingIntent
                    )
                }
            } catch (_: SecurityException) {
                alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val chatId = intent.getLongExtra("chat_id", 0L)
        val botToken = intent.getStringExtra("bot_token")
            .orEmpty()
            .ifBlank { runCatching { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("") }

        if (intent.action == ACTION_POLL_GITHUB) {
            val intervalMs = intent.getLongExtra("interval_ms", DEFAULT_POLL_INTERVAL_MS)
            scheduleGitHubPoll(context, intervalMs, chatId, botToken)

            val pollWork = OneTimeWorkRequestBuilder<AgentWorkRequest>()
                .setInputData(
                    workDataOf(
                        AgentWorkRequest.KEY_MODE to AgentWorkRequest.MODE_POLL_GITHUB,
                        AgentWorkRequest.KEY_CHAT_ID to chatId,
                        AgentWorkRequest.KEY_BOT_TOKEN to botToken
                    )
                )
                .build()

            WorkManager.getInstance(context)
                .enqueueUniqueWork("github_actions_poll_tick", ExistingWorkPolicy.REPLACE, pollWork)
            return
        }

        val prompt = intent.getStringExtra("prompt").orEmpty().trim()
        if (prompt.isBlank() || prompt == "init_probe") return

        val taskWork = OneTimeWorkRequestBuilder<AgentWorkRequest>()
            .setInputData(
                workDataOf(
                    AgentWorkRequest.KEY_PROMPT to prompt,
                    AgentWorkRequest.KEY_CHAT_ID to chatId,
                    AgentWorkRequest.KEY_BOT_TOKEN to botToken
                )
            )
            .build()

        WorkManager.getInstance(context)
            .enqueueUniqueWork("alarm_task_${System.currentTimeMillis()}", ExistingWorkPolicy.REPLACE, taskWork)
    }
}
