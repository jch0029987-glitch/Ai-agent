package com.jeremy.ai.agent

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.jeremy.ai.agent.ui.AgentChatScreen
import com.jeremy.ai.backend.ShellSessionManager
import com.jeremy.ai.backend.configureRouting
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.sse.SSE
import io.ktor.server.websocket.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {

    private var ktorServer: EmbeddedServer<*, *>? = null
    private var agentManager: AgentManager? = null
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false

    private val _voiceTriggerCount = MutableStateFlow(0)
    val voiceTriggerCount: StateFlow<Int> = _voiceTriggerCount.asStateFlow()

    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.SEND_SMS,
        Manifest.permission.READ_SMS,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
        "com.termux.permission.RUN_COMMAND"
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (!allGranted) {
            Toast.makeText(this, "Some agent tools require permissions to execute fully.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this, this)

        ShizukuBridge.registerListeners()
        ShizukuBridge.requestPermissionIfNeeded()

        setupGlobalCrashHandler()
        checkAndRequestPermissions()
        checkAndRequestExactAlarmPermission()

        // Load persisted AI backend settings and bind Termux shell context
        AiBackendConfig.load(applicationContext)
        ShellSessionManager.appContext = applicationContext

        // 1. Initialize AgentManager and load LiteRT-LM engine from storage in background
        agentManager = AgentManager(this)
        CoroutineScope(Dispatchers.IO).launch {
            agentManager?.setupEngineFromStorage("gemma-4-E2B-it.litertlm")
        }

        restoreGitHubActionsPollIfConfigured()
        startEmbeddedServer()
        startTelegramBridge()

        // --- DIRECT STARTUP TELEGRAM API TEST ---
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val client = HttpClient(CIO)
                val token = runCatching { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("")
                if (token.isNotBlank()) {
                    val url = "https://api.telegram.org/bot$token/getMe"
                    val response = client.get(url).bodyAsText()
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(this@MainActivity, "API Test OK: $response", Toast.LENGTH_LONG).show()
                    }
                }
                client.close()
            } catch (e: Exception) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this@MainActivity, "API Test Failed: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
        // ----------------------------------------

        setContent {
            var backendSettings by remember {
                mutableStateOf(AiBackendConfig.load(applicationContext))
            }
            var showStartupDialog by remember {
                mutableStateOf(backendSettings.showOnStartup)
            }
            val triggerSignal by voiceTriggerCount.collectAsState()

            MaterialTheme {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AgentChatScreen(
                        requestBatteryExemption = { requestIgnoreBatteryOptimizations() },
                        voiceTriggerSignal = triggerSignal,
                        onSpeakReply = { text -> speakAssistantReply(text) },
                        onStopSpeaking = { stopSpeaking() }
                    )

                    if (showStartupDialog) {
                        BackendStartupDialog(
                            initialSettings = backendSettings,
                            onConfirm = { updated ->
                                val saved = AiBackendConfig.save(applicationContext, updated)
                                backendSettings = saved
                                showStartupDialog = false
                                restoreGitHubActionsPollIfConfigured()
                                startEmbeddedServer()
                                startTelegramBridge()
                            },
                            onDismiss = {
                                showStartupDialog = false
                            }
                        )
                    }
                }
            }
        }

        handleAssistantIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAssistantIntent(intent)
    }

    private fun handleAssistantIntent(intent: Intent?) {
        val triggeredByAssistant = intent?.getBooleanExtra("TRIGGERED_BY_ASSISTANT", false) == true ||
            intent?.getBooleanExtra("start_voice_listening", false) == true ||
            intent?.action == Intent.ACTION_ASSIST ||
            intent?.action == "com.jeremy.ai.agent.ACTION_VOICE_ASSIST"

        if (triggeredByAssistant) {
            _voiceTriggerCount.value = _voiceTriggerCount.value + 1
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val langResult = tts?.setLanguage(Locale.getDefault())
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            tts?.setAudioAttributes(audioAttrs)
            ttsReady = langResult != TextToSpeech.LANG_MISSING_DATA &&
                langResult != TextToSpeech.LANG_NOT_SUPPORTED
        } else {
            ttsReady = false
            Log.w("MainActivity", "TextToSpeech init failed with status=$status")
        }
    }

    fun speakAssistantReply(rawText: String) {
        if (!ttsReady) return
        val cleaned = rawText
            .replace(Regex("```[\\s\\S]*?```"), " code block ")
            .replace(Regex("[`*_#>-]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isNotEmpty()) {
            tts?.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, "agent_tts_${System.currentTimeMillis()}")
        }
    }

    fun stopSpeaking() {
        try {
            tts?.stop()
        } catch (e: Exception) {
            Log.w("MainActivity", "Failed to stop TTS", e)
        }
    }

    private fun restoreGitHubActionsPollIfConfigured() {
        val repos = GitHubTokenStore.getWatchedRepos(applicationContext)
        if (repos.isEmpty()) return

        val chatId = GitHubTokenStore.getAlertChatId(applicationContext)
            .takeIf { it != 0L }
            ?: TelegramChatContext.activeChatId
            ?: 0L

        val botToken = GitHubTokenStore.getAlertBotToken(applicationContext)
            .ifBlank { TelegramChatContext.botToken }
            .ifBlank { runCatching { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("") }

        if (chatId != 0L && botToken.isNotBlank()) {
            AlarmReceiver.scheduleGitHubPoll(
                context = applicationContext,
                chatId = chatId,
                botToken = botToken
            )
            Log.i("MainActivity", "Scheduled GitHub Actions poll for ${repos.size} watched repo(s) in chat $chatId.")
        }
    }

    private fun startTelegramBridge() {
        try {
            val intent = Intent(this, TelegramBridgeService::class.java)
            startService(intent)
            Log.i("MainActivity", "TelegramBridgeService successfully started.")
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to start TelegramBridgeService", e)
            Toast.makeText(this, "Telegram Bridge failed: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startEmbeddedServer() {
        try {
            if (ktorServer == null) {
                // Bound to 0.0.0.0 to accept remote connections from local network clients (like Google TV)
                ktorServer = embeddedServer(Netty, port = 8080, host = "0.0.0.0") {
                    install(WebSockets) {
                        pingPeriod = 15.seconds
                        timeout = 15.seconds
                        maxFrameSize = Long.MAX_VALUE
                        masking = false
                    }
                    install(SSE)
                    install(ContentNegotiation) {
                        json(Json {
                            ignoreUnknownKeys = true
                            isLenient = true
                            prettyPrint = true
                        })
                    }
                    configureRouting()
                }.start(wait = false)
                Log.i("MainActivity", "Ktor Netty server successfully started on 0.0.0.0:8080 with MCP & SSE support")
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to start embedded Ktor server", e)
            Toast.makeText(this, "Server start error: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        ShizukuBridge.unregisterListeners()
        stopSpeaking()
        tts?.shutdown()
        tts = null
        super.onDestroy()
        try {
            ktorServer?.stop(1000, 2000)
            ktorServer = null
        } catch (e: Exception) {
            Log.e("MainActivity", "Error stopping Ktor server", e)
        }
        try {
            agentManager?.shutdown()
            agentManager = null
        } catch (e: Exception) {
            Log.e("MainActivity", "Error shutting down AgentManager", e)
        }
    }

    private fun checkAndRequestExactAlarmPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager

            try {
                val dummyIntent = Intent(this, AlarmReceiver::class.java).apply {
                    putExtra("chat_id", 0L)
                    putExtra("prompt", "init_probe")
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    this, 8888, dummyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 86400000L, pendingIntent)
            } catch (e: Exception) {
                Log.e("MainActivity", "Failed to force alarm registration probe", e)
            }

            if (!alarmManager.canScheduleExactAlarms()) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (e: Exception) {
                    Log.e("MainActivity", "Failed to request exact alarm permission", e)
                }
            }
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (e: Exception) {
                    Log.e("MainActivity", "Failed to open battery optimization settings", e)
                }
            }
        }
    }

    private fun setupGlobalCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val stackTrace = throwable.stackTraceToString()
            val errorMsg = if (stackTrace.length > 500) stackTrace.substring(0, 500) + "..." else stackTrace

            NotificationHelper.postError(
                applicationContext,
                "Fatal Crash (${thread.name})",
                errorMsg
            )

            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun checkAndRequestPermissions() {
        val missingPermissions = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()

        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions)
        }
    }
}
