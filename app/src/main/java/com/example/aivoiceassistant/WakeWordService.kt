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
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import ai.picovoice.porcupine.Porcupine
import ai.picovoice.porcupine.PorcupineActivationRefusedException
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.*
import javax.inject.Inject

/**
 * Full WakeWordService implementation — robust and defensive.
 *
 * - Detects missing/invalid Picovoice access key and avoids crashing.
 * - Shows notifications for missing microphone permission or invalid key.
 * - Manages WakeWordManager lifecycle, overlay UI, speech recognizer, and TTS.
 *
 * Notes:
 * - Keep android:foregroundServiceType="microphone" in AndroidManifest for this service.
 * - Do not log or expose full API keys in production logs.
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
    }

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        Log.i(TAG, "Service onCreate")

        // Create notification channel and start foreground defensively
        createNotificationChannel()
        try {
            startForeground(NOTIF_ID, createNotification())
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed in onCreate: ${e.message}", e)
        }

        setupTextToSpeech()
        try {
            geminiRepository.setApiKey(BuildConfig.GEMINI_API_KEY)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to set Gemini API key in repository: ${e.message}", e)
        }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        // Check access key early and log masked presence
        val accessKey = BuildConfig.PICOVOICE_ACCESS_KEY ?: ""
        Log.i(TAG, "Picovoice access key present: ${if (accessKey.isNotBlank()) "YES" else "NO"}")
        if (accessKey.isBlank()) {
            notifyKeyInvalid("Missing Picovoice key. Please add PICOVOICE_ACCESS_KEY to local.properties and rebuild.")
            wakeWordManager = null
        } else {
            // Try to initialize WakeWordManager, catching activation-specific exceptions
            try {
                wakeWordManager = WakeWordManager(
                    context = this,
                    accessKey = accessKey,
                    builtInKeyword = Porcupine.BuiltInKeyword.HEY_SIRI,
                    sensitivity = 0.9f,
                    onWakeWordDetected = {
                        serviceScope.launch {
                            Log.i(TAG, "Wake word callback invoked")
                            try { wakeWordManager?.stop() } catch (e: Exception) { Log.w(TAG, "Error stopping wakeWordManager after detection: ${e.message}", e) }
                            showOverlay()
                        }
                    }
                )
            } catch (e: PorcupineActivationRefusedException) {
                Log.e(TAG, "Porcupine activation refused: ${e.message}", e)
                notifyKeyInvalid("Picovoice activation refused. The access key may be invalid, expired, or restricted. Regenerate key and update local.properties.")
                wakeWordManager = null
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create WakeWordManager: ${e.message}", e)
                notifyKeyInvalid("Porcupine initialization failed: ${e.message}")
                wakeWordManager = null
            }
        }

        // Only start wake-word listening if permission is granted and manager initialized.
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                wakeWordManager?.start() ?: Log.w(TAG, "WakeWordManager null; not starting listening")
            } catch (e: Exception) {
                Log.e(TAG, "Error starting wakeWordManager: ${e.message}", e)
            }
        } else {
            Log.w(TAG, "RECORD_AUDIO permission not granted. WakeWordManager not started in onCreate.")
            notifyPermissionNeeded()
        }

        setupSpeechRecognizer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand: called")
        try {
            startForeground(NOTIF_ID, createNotification())
        } catch (e: Exception) {
            Log.w(TAG, "onStartCommand: startForeground failed or already started: ${e.message}")
        }

        val hasMic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            Log.w(TAG, "onStartCommand: RECORD_AUDIO permission not granted. Will not start wake-word listening.")
            notifyPermissionNeeded()
            return START_STICKY
        }

        if (wakeWordManager == null) {
            val accessKey = BuildConfig.PICOVOICE_ACCESS_KEY ?: ""
            if (accessKey.isBlank()) {
                notifyKeyInvalid("Missing Picovoice key. Please add PICOVOICE_ACCESS_KEY to local.properties and rebuild.")
                return START_STICKY
            }
            try {
                wakeWordManager = WakeWordManager(
                    context = this,
                    accessKey = accessKey,
                    builtInKeyword = Porcupine.BuiltInKeyword.HEY_SIRI,
                    sensitivity = 0.9f,
                    onWakeWordDetected = {
                        serviceScope.launch {
                            try { wakeWordManager?.stop() } catch (e: Exception) { Log.w(TAG, "Error stopping wakeWordManager: ${e.message}", e) }
                            showOverlay()
                        }
                    }
                )
            } catch (e: PorcupineActivationRefusedException) {
                Log.e(TAG, "Porcupine activation refused on onStartCommand: ${e.message}", e)
                notifyKeyInvalid("Picovoice activation refused. The access key may be invalid, expired, or restricted.")
                wakeWordManager = null
                return START_STICKY
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create WakeWordManager in onStartCommand: ${e.message}", e)
                notifyKeyInvalid("Porcupine initialization failed: ${e.message}")
                wakeWordManager = null
                return START_STICKY
            }
        }

        try {
            wakeWordManager?.start()
        } catch (e: Exception) {
            Log.e(TAG, "onStartCommand: failed to start wakeWordManager: ${e.message}", e)
        }

        return START_STICKY
    }

    /**
     * Notify the user that microphone permission is required and provide a quick action to open app settings.
     */
    private fun notifyPermissionNeeded() {
        try {
            val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else
                PendingIntent.FLAG_UPDATE_CURRENT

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

    /**
     * Notify the user that the Picovoice access key is missing/invalid and provide an action to open the app.
     * This avoids repeated crashes when Porcupine fails to initialize.
     */
    private fun notifyKeyInvalid(message: String) {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else
                PendingIntent.FLAG_UPDATE_CURRENT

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

    private fun showOverlay() {
        if (overlayView != null) return

        // If overlay permission not granted, log and open MainActivity so user can grant it
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Log.w(TAG, "showOverlay(): overlay permission not granted. Please grant to see visual overlay.")
            val launch = Intent(this, MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            startActivity(launch)
            return
        }

        overlayStatusText.value = "Listening..."
        overlayAiResponse.value = null
        isMicListening.value = false
        serviceMessages.clear()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM }

        overlayView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(this@WakeWordService)
            setViewTreeViewModelStoreOwner(object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore get() = ViewModelStore()
            })

            setContent {
                MaterialTheme {
                    AssistantOverlayUi(
                        statusText = overlayStatusText.value,
                        aiResponse = overlayAiResponse.value,
                        isMicActive = isMicListening.value,
                        onCloseClick = {
                            try { speechRecognizer?.cancel() } catch (e: Exception) { Log.w(TAG, "SpeechRecognizer cancel failed") }
                            try { textToSpeech.stop() } catch (e: Exception) { /* ignore */ }
                            hideOverlay()
                        }
                    )
                }
            }
        }

        try {
            windowManager.addView(overlayView, params)
            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay view: ${e.message}", e)
            overlayView = null
            return
        }

        startListeningForCommand()
    }

    private fun hideOverlay() {
        serviceScope.launch {
            overlayView?.let {
                try {
                    lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                    windowManager.removeView(it)
                } catch (e: Exception) {
                    Log.w(TAG, "hideOverlay: error removing view: ${e.message}", e)
                } finally {
                    overlayView = null
                    // Restart wake word listening after overlay removed if permission exists
                    try {
                        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            wakeWordManager?.start()
                        } else {
                            Log.w(TAG, "hideOverlay(): RECORD_AUDIO permission not granted; not restarting wakeWordManager")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "hideOverlay(): error restarting wakeWordManager: ${e.message}", e)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "Service onDestroy: cleaning up")
        try { textToSpeech.shutdown() } catch (e: Exception) { Log.w(TAG, "TTS shutdown failed: ${e.message}", e) }
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        try { wakeWordManager?.delete() } catch (e: Exception) { Log.w(TAG, "wakeWordManager.delete failed: ${e.message}", e) }
        try { speechRecognizer?.destroy() } catch (e: Exception) { Log.w(TAG, "speechRecognizer.destroy failed: ${e.message}", e) }
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                Log.w(TAG, "onDestroy: error removing overlay view: ${e.message}", e)
            }
            overlayView = null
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

    private fun startListeningForCommand() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListeningForCommand failed: ${e.message}", e)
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

    override fun onBind(intent: Intent?): IBinder? = null
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry
}

/** Lifecycle owner helper for the overlay view tree */
class ServiceLifecycleOwner : LifecycleOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    fun handleLifecycleEvent(event: Lifecycle.Event) = lifecycleRegistry.handleLifecycleEvent(event)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
}

@Composable
fun AssistantOverlayUi(
    statusText: String,
    aiResponse: String?,
    isMicActive: Boolean,
    onCloseClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
    ) {
        Column(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (isMicActive) Icons.Default.Mic else Icons.Default.MicOff,
                        contentDescription = "Microphone Status"
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(onClick = onCloseClick) {
                        Icon(Icons.Default.Close, contentDescription = "Close Bar")
                    }
                }
            }

            if (!aiResponse.isNullOrEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Divider()
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = aiResponse, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
