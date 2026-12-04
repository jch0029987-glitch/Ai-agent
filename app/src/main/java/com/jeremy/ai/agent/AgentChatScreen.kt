package com.jeremy.ai.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Environment
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.jeremy.ai.agent.AgentUiState
import com.jeremy.ai.agent.AgentViewModel
import com.jeremy.ai.agent.AiBackendConfig
import com.jeremy.ai.agent.AiBackendMode
import com.jeremy.ai.agent.BackendStartupDialog
import com.jeremy.ai.agent.GitHubTokenStore
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentChatScreen(
    viewModel: AgentViewModel = viewModel(),
    requestBatteryExemption: () -> Unit = {},
    voiceTriggerSignal: Int = 0,
    onSpeakReply: (String) -> Unit = {},
    onStopSpeaking: () -> Unit = {}
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val currentSession = viewModel.currentSession
    val messages = currentSession?.messages ?: emptyList()

    var backendSettings by remember { mutableStateOf(AiBackendConfig.currentSettings) }
    var showBackendDialog by remember { mutableStateOf(false) }
    var showGitHubDialog by remember { mutableStateOf(false) }
    var showModelLoader by remember { mutableStateOf(false) }
    var showSessionSheet by remember { mutableStateOf(false) }

    // Updated to match the fixed sequence-length MediaPipe .task file name
    var modelPathInput by remember { mutableStateOf("qwen.task") }
    var promptInput by remember { mutableStateOf("") }

    // State to toggle the built-in Error Log Viewer dialog
    var showLogDialog by remember { mutableStateOf(false) }

    // Speech-to-Text & TTS state
    var isListening by remember { mutableStateOf(false) }
    var isSpeaking by remember { mutableStateOf(false) }
    var lastSpokenMessageId by remember { mutableStateOf<String?>(null) }

    val chatListState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val speechRecognizer = remember(context) {
        if (SpeechRecognizer.isRecognitionAvailable(context)) {
            SpeechRecognizer.createSpeechRecognizer(context)
        } else {
            null
        }
    }

    fun stopSpeechOutput() {
        onStopSpeaking()
        isSpeaking = false
    }

    fun startVoiceCapture() {
        stopSpeechOutput()
        val hasAudioPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasAudioPermission || speechRecognizer == null) {
            return
        }

        val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }

        speechRecognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {}

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                isListening = false
            }

            override fun onError(error: Int) {
                isListening = false
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val transcript = matches?.firstOrNull()?.trim().orEmpty()
                if (transcript.isNotEmpty()) {
                    promptInput = ""
                    viewModel.generateResponseForCurrentSession(transcript)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val partialText = partials?.firstOrNull()?.trim().orEmpty()
                if (partialText.isNotEmpty()) {
                    promptInput = partialText
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        try {
            speechRecognizer.cancel()
            speechRecognizer.startListening(recognizerIntent)
        } catch (_: Exception) {
            isListening = false
        }
    }

    fun stopVoiceCapture() {
        try {
            speechRecognizer?.stopListening()
        } catch (_: Exception) {
        }
        isListening = false
    }

    DisposableEffect(speechRecognizer) {
        onDispose {
            onStopSpeaking()
            speechRecognizer?.destroy()
        }
    }

    // Auto-start listening when triggered via default assistant gesture
    LaunchedEffect(voiceTriggerSignal) {
        if (voiceTriggerSignal > 0) {
            startVoiceCapture()
        }
    }

    // Speak the latest non-user reply when generation completes
    LaunchedEffect(uiState, messages.size) {
        if (uiState is AgentUiState.Success) {
            val latestReply = messages.lastOrNull {
                !it.sender.equals("user", ignoreCase = true) && !it.sender.equals("you", ignoreCase = true)
            }
            if (latestReply != null) {
                val fingerprint = "${latestReply.sender}:${latestReply.text.hashCode()}"
                if (fingerprint != lastSpokenMessageId) {
                    lastSpokenMessageId = fingerprint
                    isSpeaking = true
                    onSpeakReply(latestReply.text)
                }
            }
        }
    }

    // Scroll to bottom when new messages arrive
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            chatListState.animateScrollToItem(messages.size - 1)
        }
    }

    val isBusy = uiState is AgentUiState.Loading || uiState is AgentUiState.Generating
    val backendLabel = if (backendSettings.mode == AiBackendMode.OLLAMA) {
        val visionTag = backendSettings.ollamaVisionModel?.let { " + $it" } ?: ""
        "Ollama • ${backendSettings.ollamaCoderModel}$visionTag"
    } else {
        "Local LiteRT-LM"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // Minimal Gemini/ChatGPT-inspired Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Muse",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { showSessionSheet = true }
                    ) {
                        Text(
                            text = "Sessions",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ServerStatusBadge(isOnline = viewModel.isServerRunning)
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable {
                                backendSettings = AiBackendConfig.load(context)
                                showBackendDialog = true
                            }
                    ) {
                        Text(
                            text = backendLabel,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { showGitHubDialog = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("GitHub", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { showModelLoader = !showModelLoader },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("Model", fontSize = 12.sp)
                }
                IconButton(
                    onClick = { showLogDialog = true },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = "View Error Logs",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
                FilledTonalButton(
                    onClick = requestBatteryExemption,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("Battery", fontSize = 12.sp)
                }
            }
        }

        // Collapsible Local Model Loader (keeps main canvas clean unless expanded)
        if (showModelLoader) {
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = modelPathInput,
                        onValueChange = { modelPathInput = it },
                        label = { Text("Local Model File / Path") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            viewModel.initializeModelFromDownloads(modelPathInput)
                            showModelLoader = false
                        }
                    ) {
                        Text("Load")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Compact Status Pill when active, listening, speaking, or errored
        val (statusBg, statusFg, statusText) = when {
            isListening -> Triple(
                MaterialTheme.colorScheme.primaryContainer,
                MaterialTheme.colorScheme.onPrimaryContainer,
                "Listening..."
            )
            uiState is AgentUiState.Loading -> Triple(
                MaterialTheme.colorScheme.surfaceContainerHigh,
                MaterialTheme.colorScheme.onSurface,
                (uiState as AgentUiState.Loading).message
            )
            uiState is AgentUiState.Generating -> Triple(
                MaterialTheme.colorScheme.tertiaryContainer,
                MaterialTheme.colorScheme.onTertiaryContainer,
                "Thinking..."
            )
            uiState is AgentUiState.Error -> Triple(
                MaterialTheme.colorScheme.errorContainer,
                MaterialTheme.colorScheme.onErrorContainer,
                "Error: ${(uiState as AgentUiState.Error).message}"
            )
            else -> Triple(null, null, null)
        }

        if (statusText != null && statusBg != null && statusFg != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = statusBg,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Text(
                    text = statusText,
                    color = statusFg,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

        // Main Conversation Canvas or Empty Starter State
        if (messages.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 24.dp)
                ) {
                    Text(
                        text = "What can I help with?",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Voice assistant, device controls, GitHub CI, or local models.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                state = chatListState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 4.dp)
            ) {
                items(messages) { msg ->
                    val isUser = msg.sender.equals("user", ignoreCase = true) ||
                        msg.sender.equals("you", ignoreCase = true)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                    ) {
                        Surface(
                            shape = RoundedCornerShape(
                                topStart = 18.dp,
                                topEnd = 18.dp,
                                bottomStart = if (isUser) 18.dp else 4.dp,
                                bottomEnd = if (isUser) 4.dp else 18.dp
                            ),
                            color = if (isUser) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            modifier = Modifier.widthIn(max = 340.dp)
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                                if (!isUser) {
                                    Text(
                                        text = msg.sender,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                }
                                Text(
                                    text = msg.text,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (isUser) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Quick-Action Starter Chips + Stop Voice Output Chip
        val quickPrompts = listOf(
            "Check watched GitHub workflows",
            "Device battery & network status",
            "Summarize recent notifications"
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSpeaking) {
                AssistChip(
                    onClick = { stopSpeechOutput() },
                    label = {
                        Text(
                            "Stop Voice",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                )
            }
            quickPrompts.forEach { suggestion ->
                AssistChip(
                    onClick = {
                        if (!isBusy) {
                            stopSpeechOutput()
                            viewModel.generateResponseForCurrentSession(suggestion)
                        }
                    },
                    label = { Text(suggestion, fontSize = 12.sp, maxLines = 1) },
                    enabled = !isBusy
                )
            }
        }

        // Floating Composer Pill
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextField(
                    value = promptInput,
                    onValueChange = { promptInput = it },
                    placeholder = { Text("Ask Muse...") },
                    enabled = !isBusy,
                    maxLines = 4,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent
                    ),
                    modifier = Modifier.weight(1f)
                )

                TextButton(
                    onClick = {
                        if (isListening) stopVoiceCapture() else startVoiceCapture()
                    },
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (isListening) "Stop" else "Mic",
                        fontWeight = if (isListening) FontWeight.Bold else FontWeight.Medium,
                        color = if (isListening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }

                FilledIconButton(
                    onClick = {
                        val trimmed = promptInput.trim()
                        if (trimmed.isNotEmpty() && !isBusy) {
                            stopSpeechOutput()
                            promptInput = ""
                            viewModel.generateResponseForCurrentSession(trimmed)
                        }
                    },
                    enabled = !isBusy && promptInput.isNotBlank(),
                    modifier = Modifier.size(38.dp)
                ) {
                    Text("Go", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    if (showSessionSheet) {
        ModalBottomSheet(onDismissRequest = { showSessionSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Active Session",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Messages in current thread: ${messages.size}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showGitHubDialog) {
        var tokenInput by remember { mutableStateOf(GitHubTokenStore.load(context)) }
        AlertDialog(
            onDismissRequest = { showGitHubDialog = false },
            title = { Text("GitHub Personal Access Token") },
            text = {
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text("Token (ghp_... / github_pat_...)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    GitHubTokenStore.save(context, tokenInput)
                    showGitHubDialog = false
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        GitHubTokenStore.clear(context)
                        tokenInput = ""
                        showGitHubDialog = false
                    }) {
                        Text("Clear")
                    }
                    TextButton(onClick = { showGitHubDialog = false }) {
                        Text("Cancel")
                    }
                }
            }
        )
    }

    if (showBackendDialog) {
        BackendStartupDialog(
            initialSettings = backendSettings,
            onConfirm = { updated ->
                backendSettings = AiBackendConfig.save(context, updated)
                showBackendDialog = false
            },
            onDismiss = {
                showBackendDialog = false
            }
        )
    }

    // Error Log Viewer Dialog Overlay
    if (showLogDialog) {
        ErrorLogViewerDialog(onDismiss = { showLogDialog = false })
    }
}

@Composable
fun ServerStatusBadge(isOnline: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(
                    color = if (isOnline) Color(0xFF4CAF50) else Color(0xFFF44336),
                    shape = CircleShape
                )
        )
        Text(
            text = if (isOnline) "Server: Online (Port 8080)" else "Server: Offline",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
fun ErrorLogViewerDialog(onDismiss: () -> Unit) {
    var rawLogContent by remember { mutableStateOf("Loading logs...") }
    var searchQuery by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val logFile = File(downloadsDir, "agent_error_log.txt")
        rawLogContent = if (logFile.exists()) {
            logFile.readText()
        } else {
            "No error log found at ${logFile.absolutePath}"
        }

        if (rawLogContent.isNotBlank()) {
            val lineCount = rawLogContent.lines().size
            if (lineCount > 0) {
                listState.scrollToItem(lineCount - 1)
            }
        }
    }

    val filteredLines = remember(rawLogContent, searchQuery) {
        val lines = rawLogContent.lines()
        if (searchQuery.isBlank()) {
            lines
        } else {
            lines.filter { it.contains(searchQuery, ignoreCase = true) }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Agent Error Logs") },
        text = {
            Column(modifier = Modifier.fillMaxWidth().height(420.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    placeholder = { Text("Filter logs (e.g. promptAgent, SIGSEGV)...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Default.Clear, contentDescription = "Clear search")
                            }
                        }
                    },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall
                )

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(filteredLines) { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(vertical = 1.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                coroutineScope.launch {
                    if (filteredLines.isNotEmpty()) {
                        listState.animateScrollToItem(filteredLines.size - 1)
                    }
                }
            }) {
                Text("Bottom")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = {
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    val logFile = File(downloadsDir, "agent_error_log.txt")
                    if (logFile.exists()) logFile.delete()
                    rawLogContent = "Log cleared."
                    searchQuery = ""
                }) {
                    Text("Clear")
                }
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        }
    )
}
