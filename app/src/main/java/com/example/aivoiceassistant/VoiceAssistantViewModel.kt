package com.example.aivoiceassistant

import android.graphics.Bitmap
import android.speech.tts.TextToSpeech
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class Message(
    val text: String,
    val isUser: Boolean,
    val image: Bitmap? = null
)

@HiltViewModel
class VoiceAssistantViewModel @Inject constructor(
    private val geminiRepository: GeminiRepository,
    private val commandExecutor: CommandExecutor
) : ViewModel() {

    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _isListeningForWakeWord = MutableStateFlow(true)
    val isListeningForWakeWord: StateFlow<Boolean> = _isListeningForWakeWord

    fun setApiKey(key: String) {
        geminiRepository.setApiKey(key)
    }

    fun startListeningForWakeWord() { _isListeningForWakeWord.value = true }
    fun stopListeningForWakeWord() { _isListeningForWakeWord.value = false }

    /** Helper to append a message in a single place (keeps code concise) */
    private fun addMessage(message: Message) {
        _messages.value = _messages.value + message
    }

    /**
     * Clear the in-memory conversation history.
     * If you later persist history to Room/DataStore, update this method to clear persisted data too.
     */
    fun clearHistory() {
        _messages.value = emptyList()
    }

    fun processInput(input: String, tts: TextToSpeech) {
        viewModelScope.launch {
            stopListeningForWakeWord()
            addMessage(Message(input, true))
            _isLoading.value = true

            // --- Smart routing to tools or direct answer ---
            val toolKeywords = listOf(
                "open", "launch", "start", "call", "dial",
                "search", "find", "look up", "alarm", "timer", "wake me"
            )

            val isToolRequest = toolKeywords.any { keyword ->
                input.lowercase().contains(keyword)
            }

            val response: GeminiResponse = try {
                if (isToolRequest) {
                    geminiRepository.generateContent(_messages.value, enableTools = true)
                } else {
                    geminiRepository.generateContent(_messages.value, enableTools = false)
                }
            } catch (e: Exception) {
                GeminiResponse.ErrorResponse("API error: ${e.localizedMessage}")
            }

            handleGeminiResponse(response, tts)
        }
    }

    fun processImageInput(prompt: String, image: Bitmap, tts: TextToSpeech) {
        viewModelScope.launch {
            stopListeningForWakeWord()
            addMessage(Message("$prompt (with image)", true, image))
            _isLoading.value = true
            val response = try {
                geminiRepository.generateContentWithImage(prompt, image)
            } catch (e: Exception) {
                GeminiResponse.ErrorResponse("API error: ${e.localizedMessage}")
            }
            handleGeminiResponse(response, tts)
        }
    }

    private suspend fun handleGeminiResponse(response: GeminiResponse, tts: TextToSpeech) {
        when (response) {
            is GeminiResponse.TextResponse -> {
                addFinalResponse(response.text, tts)
            }
            is GeminiResponse.FunctionCall -> {
                val functionName = response.name
                val knownFunctions = listOf("setAlarm", "openApp", "callContact", "searchWeb")

                if (functionName in knownFunctions) {
                    // record the function call
                    val functionCallText = "FunctionCall:${response.name}:${response.args}"
                    addMessage(Message(functionCallText, false))

                    // execute
                    val functionResult = executeFunction(functionName, response.args)

                    // record tool result
                    addMessage(Message("Tool Result: $functionName: $functionResult", false))

                    // re-query for a final text response
                    val finalApiResponse = try {
                        geminiRepository.generateContent(_messages.value, enableTools = true)
                    } catch (e: Exception) {
                        GeminiResponse.ErrorResponse("API error: ${e.localizedMessage}")
                    }
                    handleGeminiResponse(finalApiResponse, tts)
                } else {
                    // fallback for unknown functions
                    _isLoading.value = true
                    val originalUserMessage = _messages.value.lastOrNull { it.isUser }
                    if (originalUserMessage != null) {
                        val fallbackResponse = try {
                            geminiRepository.generateContent(
                                history = listOf(originalUserMessage),
                                enableTools = false
                            )
                        } catch (e: Exception) {
                            GeminiResponse.ErrorResponse("API error: ${e.localizedMessage}")
                        }
                        handleGeminiResponse(fallbackResponse, tts)
                    } else {
                        addFinalResponse("I got confused. Could you please ask again?", tts)
                    }
                }
            }
            is GeminiResponse.ErrorResponse -> {
                addFinalResponse("Error: ${response.message}", tts)
            }
        }
    }

    private fun executeFunction(name: String, args: org.json.JSONObject): String {
        return try {
            when (name) {
                "setAlarm" -> commandExecutor.setAlarm(args)
                "openApp" -> commandExecutor.openApp(args)
                "callContact" -> commandExecutor.callContact(args)
                "searchWeb" -> commandExecutor.searchWeb(args)
                else -> "Unknown function: $name"
            }
        } catch (e: Exception) {
            "Error executing function: ${e.localizedMessage}"
        }
    }

    private fun addFinalResponse(text: String, tts: TextToSpeech) {
        _isLoading.value = false
        addMessage(Message(text, false))
        try {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, null)
        } catch (e: Exception) {
            // TTS might throw on some devices — ignore so UI still updates
        }
        startListeningForWakeWord()
    }
}
