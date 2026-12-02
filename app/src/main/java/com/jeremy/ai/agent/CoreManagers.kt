package com.jeremy.ai.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.serialization.Serializable
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// ==========================================
// 1. Telegram Approval Store
// ==========================================
object TelegramApprovalStore {
    val pendingApprovals = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
}

// ==========================================
// 2. Chat Session Manager
// ==========================================
object ChatSessionManager {
    private val sessions = ConcurrentHashMap<String, MutableList<Pair<String, String>>>()
    fun getHistory(clientId: String) = sessions.getOrPut(clientId) { mutableListOf() }
    fun clearSession(clientId: String) { sessions.remove(clientId) }
    fun appendMessage(clientId: String, role: String, content: String) {
        getHistory(clientId).add(Pair(role, content))
    }
}

// ==========================================
// 3. Shell Session & Termux Bridge Manager
// ==========================================
object ShellSessionManager {
    lateinit var appContext: Context

    private val workingDirectories = ConcurrentHashMap<Long, File>()
    private val pendingResults = ConcurrentHashMap<Int, CompletableFuture<String>>()
    private val atomicId = AtomicInteger(0)

    fun executeCommand(context: Context, chatId: Long, command: String): String {
        val currentDir = workingDirectories.getOrPut(chatId) { File("/data/data/com.termux/files/home") }

        if (command.trim().startsWith("cd ")) {
            val targetDir = command.trim().removePrefix("cd").trim()
            val newDir = if (targetDir.startsWith("/")) File(targetDir) else File(currentDir, targetDir)
            return if (newDir.exists() && newDir.isDirectory) {
                workingDirectories[chatId] = newDir.canonicalFile
                "Directory changed to: ${newDir.canonicalPath}"
            } else {
                "Error: Directory not found: $targetDir"
            }
        }

        val executionId = atomicId.incrementAndGet()
        val future = CompletableFuture<String>()
        pendingResults[executionId] = future

        try {
            val callbackIntent = Intent(context, TermuxResultReceiver::class.java).apply {
                putExtra("execution_id", executionId)
            }

            val pendingIntent = PendingIntent.getBroadcast(
                context,
                executionId,
                callbackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val intent = Intent().apply {
                setClassName("com.termux", "com.termux.app.RunCommandService")
                action = "com.termux.RUN_COMMAND"
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/sh")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", command))
                putExtra("com.termux.RUN_COMMAND_WORKDIR", currentDir.absolutePath)
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pendingIntent)
            }

            context.startForegroundService(intent)

            return try {
                future.get(5, TimeUnit.SECONDS) ?: "Command executed with no output."
            } catch (_: java.util.concurrent.TimeoutException) {
                "Error: Termux execution timed out waiting for callback."
            } finally {
                pendingResults.remove(executionId)
            }
        } catch (e: Exception) {
            pendingResults.remove(executionId)
            return "Termux Intent dispatch error: ${e.localizedMessage}"
        }
    }

    fun handleResult(executionId: Int, intent: Intent, bundle: Bundle?) {
        val future = pendingResults.remove(executionId) ?: return

        val allExtras = mutableMapOf<String, Any?>()
        bundle?.keySet()?.forEach { key -> allExtras[key] = bundle.get(key) }
        intent.extras?.keySet()?.forEach { key -> allExtras["intent_$key"] = intent.extras?.get(key) }

        val stdout = bundle?.getString("stdout")
            ?: bundle?.getString("com.termux.RUN_COMMAND_STDOUT")
            ?: bundle?.getString("com.termux.plugin.result.bundle.stdout")
            ?: intent.getStringExtra("stdout")
            ?: intent.getStringExtra("com.termux.RUN_COMMAND_STDOUT")
            ?: allExtras.entries.firstOrNull {
                it.key.contains("stdout", true) || it.key.contains("output", true)
            }?.value?.toString()
            ?: allExtras.entries.firstOrNull { it.value is String && (it.value as String).length > 5 }?.value?.toString()
            ?: "Command completed successfully."

        future.complete(stdout.take(4000))
    }
}

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val executionId = intent.getIntExtra("execution_id", -1)
        val bundle = intent.getBundleExtra("com.termux.plugin.result.bundle")
            ?: intent.getBundleExtra("result")
            ?: intent.extras
        ShellSessionManager.handleResult(executionId, intent, bundle)
    }
}

// ==========================================
// 4. Telegram HTTP Request Helpers
// ==========================================
private fun <T> executeTelegramRequest(block: () -> T?): T? {
    var maxRetries = 3
    var delayMs = 1000L
    while (maxRetries > 0) {
        try {
            return block()
        } catch (_: Exception) {
            maxRetries--
            if (maxRetries == 0) break
            try {
                Thread.sleep(delayMs)
            } catch (_: Exception) {
            }
            delayMs *= 2
        }
    }
    return null
}

internal fun sendTelegramMessage(botToken: String, chatId: Long, text: String): Long? = executeTelegramRequest {
    val url = java.net.URL("https://api.telegram.org/bot$botToken/sendMessage")
    val conn = url.openConnection() as java.net.HttpURLConnection
    conn.requestMethod = "POST"
    conn.setRequestProperty("Content-Type", "application/json")
    conn.doOutput = true
    val safeText = text.take(3900).replace("\"", "\\\"").replace("\n", "\\n")
    val payload = "{\"chat_id\": $chatId, \"text\": \"$safeText\", \"parse_mode\": \"Markdown\"}"
    conn.outputStream.write(payload.toByteArray())
    if (conn.responseCode == 200) {
        val responseStr = conn.inputStream.bufferedReader().use { it.readText() }
        "\"message_id\":(\\d+)".toRegex().find(responseStr)?.groupValues?.get(1)?.toLongOrNull()
    } else if (conn.responseCode == 429) throw java.io.IOException("Rate limited") else null
}

internal fun editTelegramMessage(botToken: String, chatId: Long, messageId: Long, newText: String): Int? = executeTelegramRequest {
    val url = java.net.URL("https://api.telegram.org/bot$botToken/editMessageText")
    val conn = url.openConnection() as java.net.HttpURLConnection
    conn.requestMethod = "POST"
    conn.setRequestProperty("Content-Type", "application/json")
    conn.doOutput = true
    val safeText = newText.take(3900).replace("\"", "\\\"").replace("\n", "\\n")
    val payload = "{\"chat_id\": $chatId, \"message_id\": $messageId, \"text\": \"$safeText\", \"parse_mode\": \"Markdown\"}"
    conn.outputStream.write(payload.toByteArray())
    if (conn.responseCode == 429) throw java.io.IOException("Rate limited")
    conn.responseCode
}

// ==========================================
// 5. WorkManager Background Worker
// ==========================================
class AgentWorkRequest(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val mode = inputData.getString("mode").orEmpty()
        val chatId = inputData.getLong("chat_id", 0L)
        val botToken = inputData.getString("bot_token")
            .orEmpty()
            .ifBlank { runCatching<String> { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("") }

        if (chatId == 0L || botToken.isBlank()) {
            return Result.failure()
        }

        if (mode == "poll_github_actions") {
            return pollGitHubActions(botToken, chatId)
        }

        val prompt = inputData.getString("prompt")?.trim().orEmpty()
        if (prompt.isEmpty() || prompt == "init_probe") {
            return Result.failure()
        }

        return try {
            val statusMsgId = sendTelegramMessage(botToken, chatId, "⏰ *Task Triggered:*\n`$prompt`")
            val response = AgentBridge.processPromptWithTelegramUpdates(
                prompt = prompt,
                botToken = botToken,
                chatId = chatId,
                messageId = statusMsgId ?: 0L
            )
            if (statusMsgId != null) {
                editTelegramMessage(botToken, chatId, statusMsgId, "✅ *Task Completed*\n\n$response")
            } else {
                sendTelegramMessage(botToken, chatId, "✅ *Task Completed*\n\n$response")
            }
            Result.success()
        } catch (e: Exception) {
            sendTelegramMessage(botToken, chatId, "❌ *Task Failed:* ${e.localizedMessage}")
            Result.retry()
        }
    }

    private suspend fun pollGitHubActions(botToken: String, chatId: Long): Result {
        return try {
            val repos = GitHubTokenStore.getWatchedRepos(applicationContext)
            if (repos.isEmpty()) return Result.success()

            val client = GitHubToolClient(applicationContext)
            for (repoSpec in repos) {
                val parts = repoSpec.split("/", limit = 2)
                if (parts.size != 2) continue
                val alert = client.getLatestNewFailedRun(parts[0], parts[1])
                if (!alert.isNullOrBlank()) {
                    sendTelegramMessage(botToken, chatId, alert)
                }
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

// ==========================================
// 6. Scheduled Tasks & Alarms Manager
// ==========================================
@Serializable
data class ScheduledTask(
    val taskId: String,
    val chatId: Long,
    val prompt: String,
    val executeAtTimestamp: Long
)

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
            val resolvedChatId = chatId?.takeIf { it != 0L }
                ?: GitHubTokenStore.getAlertChatId(context).takeIf { it != 0L }
                ?: TelegramChatContext.activeChatId
                ?: 0L

            val resolvedToken = botToken?.takeIf { it.isNotBlank() }
                ?: GitHubTokenStore.getAlertBotToken(context).takeIf { it.isNotBlank() }
                ?: TelegramChatContext.botToken.takeIf { it.isNotBlank() }
                ?: runCatching<String> { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("")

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
            .ifBlank { runCatching<String> { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("") }

        if (intent.action == ACTION_POLL_GITHUB) {
            val intervalMs = intent.getLongExtra("interval_ms", DEFAULT_POLL_INTERVAL_MS)
            scheduleGitHubPoll(context, intervalMs, chatId, botToken)

            val pollData = Data.Builder()
                .putString("mode", "poll_github_actions")
                .putLong("chat_id", chatId)
                .putString("bot_token", botToken)
                .build()

            val pollWork = OneTimeWorkRequestBuilder<AgentWorkRequest>()
                .setInputData(pollData)
                .build()

            WorkManager.getInstance(context)
                .enqueueUniqueWork("github_actions_poll_tick", ExistingWorkPolicy.REPLACE, pollWork)
            return
        }

        val prompt = intent.getStringExtra("prompt")?.trim().orEmpty()
        if (prompt.isEmpty() || prompt == "init_probe") return

        val inputData = Data.Builder()
            .putString("prompt", prompt)
            .putLong("chat_id", chatId)
            .putString("bot_token", botToken)
            .build()

        val workRequest = OneTimeWorkRequestBuilder<AgentWorkRequest>()
            .setInputData(inputData)
            .build()

        WorkManager.getInstance(context).enqueue(workRequest)
    }
}
