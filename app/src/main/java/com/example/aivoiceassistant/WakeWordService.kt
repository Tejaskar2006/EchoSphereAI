package com.example.aivoiceassistant

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Snooze
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import ai.picovoice.porcupine.Porcupine
import ai.picovoice.porcupine.PorcupineActivationRefusedException
import com.example.aivoiceassistant.ui.AssistantHomeScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.*
import javax.inject.Inject
import dagger.hilt.android.AndroidEntryPoint

/**
 * WakeWordService — now with:
 *  - compact mini overlay
 *  - tap-to-expand into AssistantHomeScreen(compact = true)
 *  - slide up/down animations
 *  - quick actions: mic mute/unmute, snooze wake listening
 *
 * Replace your existing WakeWordService.kt with this file.
 */
@AndroidEntryPoint
class WakeWordService : Service(), SavedStateRegistryOwner {

    @Inject lateinit var geminiRepository: GeminiRepository
    @Inject lateinit var commandExecutor: CommandExecutor

    private lateinit var textToSpeech: TextToSpeech
    private lateinit var windowManager: WindowManager
    private var overlayView: ComposeView? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var wakeWordManager: WakeWordManager? = null

    // State for overlay UI
    private var overlayStatusText = mutableStateOf("Listening for wake word...")
    private var overlayAiResponse = mutableStateOf<String?>(null)
    private var isMicListening = mutableStateOf(false)
    private var serviceMessages = mutableStateListOf<Message>()

    // Overlay control states
    private var overlayVisible = mutableStateOf(false)        // whether overlay is currently visible
    private var overlayExpanded = mutableStateOf(false)       // mini -> expanded
    private var micMuted = mutableStateOf(false)              // quick mic mute toggle
    private var snoozed = mutableStateOf(false)               // snooze state
    private var snoozeEndsAt = mutableStateOf(0L)             // timestamp when snooze ends

    // Service lifecycle & saved state
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override val lifecycle: Lifecycle get() = lifecycleOwner.lifecycle
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val lifecycleOwner = ServiceLifecycleOwner()

    companion object {
        private const val TAG = "WakeWordService"
        private const val NOTIF_ID = 1001
        private const val CHANNEL_ID = "wake_word_channel"
        private const val PERMISSION_NOTIFICATION_ID = 2001
        private const val KEY_NOTIFICATION_ID = 2002

        // Snooze default (ms)
        private const val DEFAULT_SNOOZE_MS = 60_000L // 60 seconds
    }

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        Log.i(TAG, "Service onCreate")

        createNotificationChannel()
        try { startForeground(NOTIF_ID, createNotification()) } catch (e: Exception) { Log.e(TAG, "startForeground failed: ${e.message}", e) }

        setupTextToSpeech()
        try { geminiRepository.setApiKey(BuildConfig.GEMINI_API_KEY) } catch (e: Exception) { Log.w(TAG, "Failed to set Gemini API key: ${e.message}") }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        // Picovoice init
        val accessKey = BuildConfig.PICOVOICE_ACCESS_KEY ?: ""
        Log.i(TAG, "Picovoice access key present: ${if (accessKey.isNotBlank()) "YES" else "NO"}")
        if (accessKey.isBlank()) {
            notifyKeyInvalid("Missing Picovoice key. Please add PICOVOICE_ACCESS_KEY to local.properties and rebuild.")
            wakeWordManager = null
        } else {
            try {
                wakeWordManager = WakeWordManager(
                    context = this,
                    accessKey = accessKey,
                    builtInKeyword = Porcupine.BuiltInKeyword.HEY_SIRI,
                    sensitivity = 0.9f,
                    onWakeWordDetected = {
                        serviceScope.launch {
                            Log.i(TAG, "Wake word detected callback")
                            // If snoozed, ignore detection
                            if (snoozed.value && System.currentTimeMillis() < snoozeEndsAt.value) {
                                Log.i(TAG, "Wake word ignored due to snooze until ${Date(snoozeEndsAt.value)}")
                                return@launch
                            }
                            try { wakeWordManager?.stop() } catch (e: Exception) { Log.w(TAG, "stop wakeWordManager failed: ${e.message}", e) }
                            showOverlay()
                        }
                    }
                )
            } catch (e: PorcupineActivationRefusedException) {
                Log.e(TAG, "Porcupine activation refused: ${e.message}", e)
                notifyKeyInvalid("Picovoice activation refused. The access key may be invalid, expired, or restricted.")
                wakeWordManager = null
            } catch (e: Exception) {
                Log.e(TAG, "Porcupine init failed: ${e.message}", e)
                notifyKeyInvalid("Porcupine initialization failed: ${e.message}")
                wakeWordManager = null
            }
        }

        // Start listening if permission exists
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try { wakeWordManager?.start() } catch (e: Exception) { Log.w(TAG, "start wakeWordManager failed: ${e.message}", e) }
        } else {
            notifyPermissionNeeded()
        }

        setupSpeechRecognizer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { startForeground(NOTIF_ID, createNotification()) } catch (e: Exception) { Log.w(TAG, "startForeground failed or already started: ${e.message}") }
        // If snooze expired, clear
        if (snoozed.value && System.currentTimeMillis() >= snoozeEndsAt.value) {
            snoozed.value = false
        }
        return START_STICKY
    }

    /**
     * Show the overlay (mini bar). If overlay already visible, ensure it is in mini mode.
     */
    private fun showOverlay() {
        // Don't show if already visible
        if (overlayVisible.value) {
            // if already expanded, do nothing; if expanded false, bring to front
            return
        }

        // If overlay permission not granted, open MainActivity to let user grant
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission missing; opening MainActivity for the user to grant it")
            startActivity(Intent(this, MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            return
        }

        overlayStatusText.value = "Listening..."
        overlayAiResponse.value = null
        isMicListening.value = false
        serviceMessages.clear()
        micMuted.value = false
        overlayExpanded.value = false
        overlayVisible.value = true

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM }

        overlayView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(this@WakeWordService)
            setViewTreeViewModelStoreOwner(object : ViewModelStoreOwner { override val viewModelStore: ViewModelStore get() = ViewModelStore() })

            setContent {
                MaterialTheme {
                    // Animated container: mini bar <-> expanded full compact AssistantHomeScreen
                    Box(modifier = Modifier.fillMaxWidth()) {
                        // AnimatedVisibility drives the slide up/down animation
                        AnimatedVisibility(
                            visible = overlayVisible.value,
                            enter = slideInVertically(
                                animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                                initialOffsetY = { it } // from below
                            ),
                            exit = slideOutVertically(
                                animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                                targetOffsetY = { it } // slide down on exit
                            )
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                // If expanded -> show full AssistantHomeScreen (compact)
                                if (overlayExpanded.value) {
                                    AssistantHomeScreen(
                                        compact = true,
                                        messages = serviceMessages.toList(),
                                        onMicClick = {
                                            // If mic is muted, unmute; otherwise start recognition
                                            micMuted.value = false
                                            if (!micMuted.value) startListeningFromOverlay()
                                        },
                                        onCameraClick = {
                                            // close overlay for camera actions — implementation can be added
                                            hideOverlay()
                                        },
                                        onAlarmClick = {
                                            // optional: call a sample alarm action
                                            // no-op for now
                                        },
                                        onCallClick = {
                                            // optional: call action — no-op
                                        },
                                        onWakeClick = {
                                            // when user taps wake in expanded UI, collapse back to mini
                                            overlayExpanded.value = false
                                        },
                                        onSendMessage = { text ->
                                            // send message from overlay to Gemini
                                            if (text.isNotBlank()) {
                                                serviceScope.launch {
                                                    overlayStatusText.value = "Processing..."
                                                    serviceMessages.add(Message(text, true))
                                                    // decide whether to enable tools
                                                    val toolKeywords = listOf("open", "launch", "start", "call", "dial", "search", "find", "look up", "alarm", "timer", "wake me")
                                                    val isToolRequest = toolKeywords.any { kw -> text.lowercase(Locale.getDefault()).contains(kw) }
                                                    val resp = try {
                                                        geminiRepository.generateContent(serviceMessages.toList(), enableTools = isToolRequest)
                                                    } catch (e: Exception) {
                                                        Log.e(TAG, "generateContent error: ${e.message}", e)
                                                        GeminiResponse.ErrorResponse("API error")
                                                    }
                                                    handleGeminiResponse(resp)
                                                }
                                            }
                                        }
                                    )
                                } else {
                                    // mini bar UI (compact), clickable to expand
                                    AssistantMiniBar(
                                        statusText = overlayStatusText.value,
                                        aiResponse = overlayAiResponse.value,
                                        isMicActive = isMicListening.value,
                                        micMuted = micMuted.value,
                                        snoozed = snoozed.value,
                                        onToggleMicMute = {
                                            micMuted.value = !micMuted.value
                                            if (micMuted.value) {
                                                // if currently recognizing, cancel
                                                try { speechRecognizer?.cancel() } catch (e: Exception) { Log.w(TAG, "cancel recognizer failed: ${e.message}") }
                                            } else {
                                                // if unmuted, start listening to capture immediate input
                                                startListeningFromOverlay()
                                            }
                                        },
                                        onSnoozeToggle = {
                                            if (!snoozed.value) {
                                                // snooze now for default duration
                                                snoozed.value = true
                                                snoozeEndsAt.value = System.currentTimeMillis() + DEFAULT_SNOOZE_MS
                                                // stop wake word manager
                                                try { wakeWordManager?.stop() } catch (e: Exception) { Log.w(TAG, "stop wakeWordManager for snooze failed: ${e.message}") }
                                                // schedule re-enable
                                                serviceScope.launch {
                                                    delay(DEFAULT_SNOOZE_MS)
                                                    snoozed.value = false
                                                    // only restart if overlay hidden or overlay allowed
                                                    try { wakeWordManager?.start() } catch (e: Exception) { Log.w(TAG, "restart wakeWordManager after snooze failed: ${e.message}") }
                                                }
                                            } else {
                                                // unsnooze now
                                                snoozed.value = false
                                                snoozeEndsAt.value = 0L
                                                try { wakeWordManager?.start() } catch (e: Exception) { Log.w(TAG, "restart wakeWordManager after unsnooze failed: ${e.message}") }
                                            }
                                        },
                                        onTap = {
                                            // expand to full compact assistant
                                            overlayExpanded.value = true
                                        },
                                        onClose = {
                                            hideOverlay()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        try {
            windowManager.addView(overlayView, params)
            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay view: ${e.message}", e)
            overlayView = null
            overlayVisible.value = false
            return
        }

        // After view is added, start listening if not muted
        if (!micMuted.value) startListeningFromOverlay()
    }

    /**
     * Start speech recognition from the overlay (only if not micMuted).
     */
    private fun startListeningFromOverlay() {
        if (micMuted.value) {
            Log.i(TAG, "startListeningFromOverlay skipped (mic muted)")
            return
        }
        try {
            // Reset overlay state and start recognizer
            overlayStatusText.value = "Listening..."
            overlayAiResponse.value = null
            isMicListening.value = false
            startListeningForCommand()
        } catch (e: Exception) {
            Log.w(TAG, "startListeningFromOverlay failed: ${e.message}", e)
        }
    }

    /**
     * Mini bar composable — compact UI with quick actions and tap-to-expand
     */
    @Composable
    fun AssistantMiniBar(
        statusText: String,
        aiResponse: String?,
        isMicActive: Boolean,
        micMuted: Boolean,
        snoozed: Boolean,
        onToggleMicMute: () -> Unit,
        onSnoozeToggle: () -> Unit,
        onTap: () -> Unit,
        onClose: () -> Unit
    ) {
        // Card with quick actions
        Card(
            shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight()
                .clickable { onTap() } // tapping anywhere expands
        ) {
            Row(
                modifier = Modifier
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (isMicActive && !micMuted) Icons.Default.Mic else Icons.Default.MicOff,
                    contentDescription = "Mic status",
                    tint = if (!micMuted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    modifier = Modifier.size(28.dp)
                )

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(text = if (snoozed) "Snoozed" else statusText, fontSize = 14.sp)
                    if (!aiResponse.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(text = aiResponse, fontSize = 12.sp, maxLines = 2, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f))
                    }
                }

                // quick-action: mic mute/unmute
                IconButton(onClick = {
                    onToggleMicMute()
                }) {
                    Icon(
                        imageVector = if (micMuted) Icons.Default.MicOff else Icons.Default.Mic,
                        contentDescription = if (micMuted) "Unmute mic" else "Mute mic"
                    )
                }

                // quick-action: snooze / unsnooze
                IconButton(onClick = {
                    onSnoozeToggle()
                }) {
                    Icon(imageVector = Icons.Default.Snooze, contentDescription = "Snooze")
                }

                IconButton(onClick = { onClose() }) {
                    Icon(imageVector = Icons.Default.Close, contentDescription = "Close overlay")
                }
            }
        }
    }

    /**
     * Hide overlay with exit animation. Wait for animation to finish before removing view.
     */
    private fun hideOverlay() {
        serviceScope.launch {
            // trigger exit animation
            overlayVisible.value = false
            // allow animation to complete
            delay(300)
            overlayView?.let {
                try {
                    lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                    windowManager.removeView(it)
                } catch (e: Exception) {
                    Log.w(TAG, "hideOverlay: error removing view: ${e.message}", e)
                } finally {
                    overlayView = null
                    overlayExpanded.value = false
                    // Restart wake word listening after overlay removed if not snoozed
                    try {
                        if (!snoozed.value && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            wakeWordManager?.start()
                        } else {
                            Log.i(TAG, "hideOverlay: not restarting wakeWordManager (snoozed or no permission)")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "hideOverlay: error restarting wakeWordManager: ${e.message}", e)
                    }
                }
            }
        }
    }

    // ---------- existing speech recognizer & Gemini handling (mostly unchanged) ----------

    private fun setupSpeechRecognizer() {
        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    isMicListening.value = false
                    val command = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

                    if (command != null) {
                        overlayStatusText.value = "Processing..."
                        serviceMessages.add(Message(command, true))

                        serviceScope.launch {
                            val toolKeywords = listOf("open", "launch", "start", "call", "dial", "search", "find", "look up", "alarm", "timer", "wake me")
                            val isToolRequest = toolKeywords.any { keyword -> command.lowercase(Locale.getDefault()).contains(keyword) }

                            val response: GeminiResponse = try {
                                geminiRepository.generateContent(serviceMessages.toList(), enableTools = isToolRequest)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error calling geminiRepository: ${e.message}", e)
                                GeminiResponse.ErrorResponse("API error")
                            }

                            handleGeminiResponse(response)
                        }
                    } else {
                        // nothing recognized — hide overlay
                        hideOverlay()
                    }
                }

                override fun onReadyForSpeech(params: Bundle?) {
                    overlayStatusText.value = "Listening..."
                    isMicListening.value = true
                }

                override fun onError(error: Int) {
                    Log.w(TAG, "SpeechRecognizer error: $error")
                    isMicListening.value = false
                    hideOverlay()
                }

                override fun onEndOfSpeech() { isMicListening.value = false }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize SpeechRecognizer: ${e.message}", e)
            speechRecognizer = null
        }
    }

    private suspend fun handleGeminiResponse(response: GeminiResponse) {
        when (response) {
            is GeminiResponse.TextResponse -> {
                setFinalResponse(response.text)
            }
            is GeminiResponse.FunctionCall -> {
                val functionCallText = "FunctionCall:${response.name}:${response.args}"
                serviceMessages.add(Message(functionCallText, isUser = false))
                val functionResult = executeFunction(response.name, response.args)
                serviceMessages.add(Message("Tool Result: ${response.name}: $functionResult", false))

                // Re-query API with augmented history for final text response
                val finalApiResponse = try {
                    geminiRepository.generateContent(serviceMessages.toList())
                } catch (e: Exception) {
                    Log.e(TAG, "Error re-calling Gemini after tool exec: ${e.message}", e)
                    GeminiResponse.ErrorResponse("API error")
                }
                handleGeminiResponse(finalApiResponse)
            }
            is GeminiResponse.ErrorResponse -> {
                setFinalResponse("Error: ${response.message}")
            }
        }
    }

    private fun executeFunction(name: String, args: JSONObject): String {
        return try {
            when (name) {
                "setAlarm" -> commandExecutor.setAlarm(args)
                "openApp" -> commandExecutor.openApp(args)
                "callContact" -> commandExecutor.callContact(args)
                "searchWeb" -> commandExecutor.searchWeb(args)
                else -> "Unknown function: $name"
            }
        } catch (e: Exception) {
            Log.e(TAG, "executeFunction($name) threw: ${e.message}", e)
            "Error executing function: ${e.message}"
        }
    }

    private fun setFinalResponse(text: String) {
        overlayAiResponse.value = text
        serviceMessages.add(Message(text, false))
        try {
            val params = Bundle()
            textToSpeech.speak(text, TextToSpeech.QUEUE_FLUSH, params, "final_response")
        } catch (e: Exception) {
            Log.w(TAG, "TTS speak failed: ${e.message}", e)
        }
    }

    private fun startListeningForCommand() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            // Only start if not micMuted
            if (!micMuted.value) {
                speechRecognizer?.startListening(intent)
            } else {
                Log.i(TAG, "startListeningForCommand skipped: micMuted")
            }
        } catch (e: Exception) {
            Log.e(TAG, "startListeningForCommand failed: ${e.message}", e)
        }
    }

    private fun setupTextToSpeech() {
        textToSpeech = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                textToSpeech.language = Locale.US
                textToSpeech.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == "final_response") hideOverlay()
                    }
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == "final_response") hideOverlay()
                    }
                })
            } else {
                Log.w(TAG, "TextToSpeech init unsuccessful (status=$status)")
            }
        }
    }

    private fun notifyPermissionNeeded() {
        try {
            val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else PendingIntent.FLAG_UPDATE_CURRENT

            val pendingIntent = PendingIntent.getActivity(this, 0, intent, pendingIntentFlags)

            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Microphone permission required")
                .setContentText("Tap to open app settings and enable microphone permission to allow listening.")
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()

            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(PERMISSION_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "notifyPermissionNeeded failed: ${e.message}", e)
        }
    }

    private fun notifyKeyInvalid(message: String) {
        try {
            val intent = Intent(this, MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else PendingIntent.FLAG_UPDATE_CURRENT

            val pendingIntent = PendingIntent.getActivity(this, 0, intent, pendingIntentFlags)

            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Wake-word initialization failed")
                .setContentText(message)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()

            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(KEY_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "notifyKeyInvalid failed: ${e.message}", e)
        }
    }

    private fun createNotification(): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(this, 0, notificationIntent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AI Voice Assistant")
            .setContentText("Listening for wake word...")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Wake Word Detection", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val restartServiceIntent = Intent(applicationContext, this.javaClass).also { it.setPackage(packageName) }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_ONE_SHOT
        val restartServicePendingIntent = PendingIntent.getService(applicationContext, 1, restartServiceIntent, flags)
        val alarmService = applicationContext.getSystemService(ALARM_SERVICE) as AlarmManager
        alarmService.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1000, restartServicePendingIntent)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        super.onDestroy()
        try { textToSpeech.shutdown() } catch (e: Exception) { Log.w(TAG, "TTS shutdown failed: ${e.message}") }
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        try { wakeWordManager?.delete() } catch (e: Exception) { Log.w(TAG, "wakeWordManager.delete failed: ${e.message}") }
        try { speechRecognizer?.destroy() } catch (e: Exception) { Log.w(TAG, "speechRecognizer.destroy failed: ${e.message}") }
        overlayView?.let {
            try { windowManager.removeView(it) } catch (e: Exception) { Log.w(TAG, "onDestroy: error removing overlay view: ${e.message}") }
            overlayView = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry
}

/** Lifecycle owner helper for the overlay view tree */
class ServiceLifecycleOwner : LifecycleOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    fun handleLifecycleEvent(event: Lifecycle.Event) = lifecycleRegistry.handleLifecycleEvent(event)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
}
