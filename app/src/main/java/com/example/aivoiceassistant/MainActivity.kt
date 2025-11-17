package com.example.aivoiceassistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.*
import com.example.aivoiceassistant.ui.AssistantHomeScreen
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale

@SuppressLint("RestrictedApi")
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    internal lateinit var textToSpeech: TextToSpeech
    private lateinit var speechRecognizerLauncher: ActivityResultLauncher<Intent>
    private lateinit var takePictureLauncher: ActivityResultLauncher<Void?>
    private val viewModel: VoiceAssistantViewModel by viewModels()

    // MutableState to control the visibility and content of the image prompt dialog
    internal val showImagePromptDialog = mutableStateOf<Bitmap?>(null)

    // Shared prefs keys
    private val PREFS_NAME = "echosphere_prefs"
    private val KEY_SENSITIVITY = "wake_sensitivity"
    private val KEY_DARK_THEME = "pref_dark_theme"
    private val KEY_WAKE_ENABLED = "pref_wake_enabled"

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val isRecordAudioGranted = permissions[Manifest.permission.RECORD_AUDIO] ?: false
        val isCameraGranted = permissions[Manifest.permission.CAMERA] ?: false

        if (isRecordAudioGranted) {
            startWakeWordService()
            requestBatteryOptimizationExemption()
        }
        if (!isRecordAudioGranted || !isCameraGranted) {
            showPermissionDeniedDialog()
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @SuppressLint("ContextCastToActivity")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        checkAndRequestOverlayPermission()

        textToSpeech = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                textToSpeech.language = Locale.US
            }
        }

        speechRecognizerLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == RESULT_OK) {
                val data = result.data
                val results = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                results?.firstOrNull()?.let { input ->
                    viewModel.processInput(input, textToSpeech)
                }
            }
        }

        takePictureLauncher = registerForActivityResult(
            ActivityResultContracts.TakePicturePreview()
        ) { bitmap ->
            bitmap?.let {
                // When a picture is taken, update the state to show the dialog
                showImagePromptDialog.value = it
            }
        }

        // Request the permissions we need
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.CAMERA // Ensure camera permission is requested
            )
        )

        handleWakeWordIntent(intent)

        // Load persisted preferences (sensitivity, theme, wake-enabled)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val storedSensitivity = prefs.getFloat(KEY_SENSITIVITY, 0.9f)
        val storedDarkTheme = prefs.getBoolean(KEY_DARK_THEME, false)
        val storedWakeEnabled = prefs.getBoolean(KEY_WAKE_ENABLED, true)

        // Notify WakeWordService/WakeWordManager about initial sensitivity (so it can pick it up)
        // We send a broadcast so service can listen and adapt if implemented.
        val initIntent = Intent("com.example.aivoiceassistant.ACTION_SET_SENSITIVITY")
        initIntent.putExtra("extra_sensitivity", storedSensitivity)
        sendBroadcast(initIntent)

        // Ensure Gemini API key is set in repo via ViewModel if BuildConfig has it.
        // Do not display API key in UI — we do not show or allow editing of the API key anywhere.
        viewModel.setApiKey(BuildConfig.GEMINI_API_KEY ?: "")

        setContent {
            // Compose state holders for theme, sensitivity, wake-enabled
            var darkTheme by remember { mutableStateOf(storedDarkTheme) }
            var sensitivity by remember { mutableStateOf(storedSensitivity) }
            var wakeEnabled by remember { mutableStateOf(storedWakeEnabled) }

            // collect messages from ViewModel for AssistantHomeScreen and History
            val messages by viewModel.messages.collectAsState()

            // If a picture was taken, show the image prompt dialog (same behavior as before)
            val activity = LocalContext.current as MainActivity
            val imageToShowPromptFor by activity.showImagePromptDialog
            if (imageToShowPromptFor != null) {
                ImagePromptDialog(
                    bitmap = imageToShowPromptFor!!,
                    onDismiss = { activity.showImagePromptDialog.value = null },
                    onSubmit = { prompt ->
                        // send prompt + image to the ViewModel / Gemini pipeline
                        viewModel.processImageInput(prompt, imageToShowPromptFor!!, activity.textToSpeech)
                        activity.showImagePromptDialog.value = null
                    }
                )
            }

            MaterialTheme(colorScheme = if (darkTheme) darkColorScheme() else lightColorScheme()) {
                val navController = rememberNavController()
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("echosphere AI") },
                            actions = {
                                IconButton(onClick = { navController.navigate("history") }) {
                                    Icon(Icons.Default.History, contentDescription = "History")
                                }
                                IconButton(onClick = { navController.navigate("settings") }) {
                                    Icon(Icons.Default.Settings, contentDescription = "Settings")
                                }
                            }
                        )
                    }
                ) { innerPadding ->
                    NavHost(navController = navController, startDestination = "home", modifier = Modifier.padding(innerPadding)) {
                        composable("home") {
                            AssistantHomeScreen(
                                messages = messages,
                                compact = false,
                                onMicClick = {
                                    viewModel.stopListeningForWakeWord()
                                    startSpeechRecognition(speechRecognizerLauncher)
                                },
                                onCameraClick = {
                                    viewModel.stopListeningForWakeWord()
                                    takePictureLauncher.launch(null)
                                },
                                onAlarmClick = {
                                    /* optional */
                                },
                                onCallClick = {
                                    /* optional */
                                },
                                onWakeClick = {
                                    // Ensure wake service running (toggle behavior is in Settings)
                                    if (wakeEnabled) startWakeWordService()
                                },
                                onSendMessage = { text ->
                                    viewModel.processInput(text, activity.textToSpeech)
                                }
                            )
                        }

                        composable("history") {
                            HistoryScreen(messages = messages, onBack = { navController.popBackStack() })
                        }

                        composable("settings") {
                            SettingsScreen(
                                sensitivity = sensitivity,
                                onSensitivityChange = { newValue ->
                                    sensitivity = newValue
                                    // persist
                                    prefs.edit().putFloat(KEY_SENSITIVITY, newValue).apply()
                                    // broadcast to service so it can update
                                    val b = Intent("com.example.aivoiceassistant.ACTION_SET_SENSITIVITY")
                                    b.putExtra("extra_sensitivity", newValue)
                                    sendBroadcast(b)
                                },
                                wakeEnabled = wakeEnabled,
                                onWakeEnabledChange = { enabled ->
                                    wakeEnabled = enabled
                                    prefs.edit().putBoolean(KEY_WAKE_ENABLED, enabled).apply()
                                    if (enabled) startWakeWordService() else {
                                        // If disabling, send a broadcast that service can act upon (or call stopService)
                                        try {
                                            // Attempt to stop service gracefully
                                            stopService(Intent(this@MainActivity, WakeWordService::class.java))
                                        } catch (e: Exception) {
                                            // ignore
                                        }
                                    }
                                },
                                darkTheme = darkTheme,
                                onToggleTheme = { checked ->
                                    darkTheme = checked
                                    prefs.edit().putBoolean(KEY_DARK_THEME, checked).apply()
                                },
                                onClearHistory = {
                                    // Clear history via ViewModel - implement clearHistory() on your ViewModel
                                    try {
                                        viewModel.clearHistory()
                                    } catch (e: Exception) {
                                        // If not implemented, simply clear the in-memory messages by emitting empty list
                                        // (update ViewModel accordingly if you want persistence)
                                    }
                                },
                                onBack = { navController.popBackStack() }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleWakeWordIntent(intent)
    }

    private fun handleWakeWordIntent(intent: Intent) {
        if (intent.getBooleanExtra("WAKE_WORD_DETECTED", false)) {
            startSpeechRecognition(speechRecognizerLauncher)
        }
    }

    private fun startSpeechRecognition(launcher: ActivityResultLauncher<Intent>) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toString())
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Listening...")
        }
        launcher.launch(intent)
    }

    private fun checkAndRequestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            AlertDialog.Builder(this)
                .setTitle("Permission Required")
                .setMessage("To display the assistant over other apps, please grant the overlay permission.")
                .setPositiveButton("Open Settings") { _, _ -> startActivity(intent) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun startWakeWordService() {
        val serviceIntent = Intent(this, WakeWordService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        }
    }

    private fun showPermissionDeniedDialog() {
        AlertDialog.Builder(this)
            .setTitle("Permission Required")
            .setMessage("This app needs Microphone, Camera, Contacts, and Phone permissions to function fully. Please grant them in Settings.")
            .setPositiveButton("Settings") { _, _ ->
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        try { textToSpeech.shutdown() } catch (e: Exception) { /* ignore */ }
        super.onDestroy()
    }
}

/** Minimal History screen composable */
@Composable
fun HistoryScreen(messages: List<Message>, onBack: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back")
            }
            Text("History", style = MaterialTheme.typography.headlineSmall)
        }
        Spacer(modifier = Modifier.height(12.dp))

        androidx.compose.foundation.lazy.LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Use items(items = messages) overload to avoid ambiguity
            items(items = messages) { m ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(if (m.isUser) "You" else "AI", style = MaterialTheme.typography.titleSmall)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(m.text)
                    }
                }
            }
        }
    }
}

/** Clean Settings screen - no API key displayed or editable */
@Composable
fun SettingsScreen(
    sensitivity: Float,
    onSensitivityChange: (Float) -> Unit,
    wakeEnabled: Boolean,
    onWakeEnabledChange: (Boolean) -> Unit,
    darkTheme: Boolean,
    onToggleTheme: (Boolean) -> Unit,
    onClearHistory: () -> Unit,
    onBack: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back")
            }
            Text("Settings", style = MaterialTheme.typography.headlineSmall)
        }
        Spacer(modifier = Modifier.height(12.dp))

        Text("Wake-word sensitivity", style = MaterialTheme.typography.titleMedium)
        Slider(value = sensitivity, onValueChange = onSensitivityChange, valueRange = 0.1f..1.0f)
        Spacer(modifier = Modifier.height(12.dp))

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text("Enable wake-word")
            Switch(checked = wakeEnabled, onCheckedChange = onWakeEnabledChange)
        }
        Spacer(modifier = Modifier.height(12.dp))

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text("Dark theme")
            Switch(checked = darkTheme, onCheckedChange = onToggleTheme)
        }
        Spacer(modifier = Modifier.height(20.dp))

        Divider()
        Spacer(modifier = Modifier.height(12.dp))

        Button(onClick = { onClearHistory() }, modifier = Modifier.fillMaxWidth()) {
            Text("Clear History")
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text("About", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(6.dp))
        Text("echosphere AI — assistant")
        Spacer(modifier = Modifier.height(4.dp))
        Text("Version: 1.0.0") // if you want dynamic version, fetch from package info
    }
}

/** ImagePromptDialog composable (kept in MainActivity file for the activity-overlay flow) */
@Composable
fun ImagePromptDialog(bitmap: Bitmap, onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Card {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                androidx.compose.foundation.Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Captured Image",
                    modifier = Modifier
                        .height(200.dp)
                        .fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(16.dp))
                var text by remember { mutableStateOf("") }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("What do you want to ask about this image?") },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(onClick = { if (text.isNotBlank()) onSubmit(text) }) { Text("Submit") }
                }
            }
        }
    }
}
