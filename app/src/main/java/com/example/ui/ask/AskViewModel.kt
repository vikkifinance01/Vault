package com.example.ui.ask

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiStreamEvent
import com.example.capture.HardwareProbe
import com.example.data.db.AiInsightMessage
import com.example.data.model.LogScope
import com.example.di.AppContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface AskStreamState {
    data object Idle : AskStreamState
    data object Thinking : AskStreamState
    data class Streaming(val partialText: String) : AskStreamState
    data class Error(val message: String, val failedPrompt: String) : AskStreamState
}

data class AskUiState(
    val scope: LogScope = LogScope.TODAY,
    val messages: List<AiInsightMessage> = emptyList(),
    val streamState: AskStreamState = AskStreamState.Idle,
    val inputText: String = ""
)

class AskViewModel(
    private val appContext: Context,
    private val container: AppContainer
) : ViewModel() {

    private val _scope = MutableStateFlow(LogScope.TODAY)
    private val _streamState = MutableStateFlow<AskStreamState>(AskStreamState.Idle)
    private val _inputText = MutableStateFlow("")
    private var activeJob: Job? = null

    val uiState: StateFlow<AskUiState> = combine(
        _scope,
        container.repository.aiMessagesFlow,
        _streamState,
        _inputText
    ) { scope, messages, stream, input ->
        AskUiState(
            scope = scope,
            messages = messages,
            streamState = stream,
            inputText = input
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AskUiState()
    )

    fun setScope(scope: LogScope) {
        _scope.value = scope
    }

    fun updateInput(text: String) {
        _inputText.value = text
    }

    fun submitQuestion(overridePrompt: String? = null) {
        val question = (overridePrompt ?: _inputText.value).trim()
        if (question.isEmpty()) return
        if (_streamState.value is AskStreamState.Thinking || _streamState.value is AskStreamState.Streaming) {
            return
        }

        if (overridePrompt == null) {
            _inputText.value = ""
        }
        val currentScope = _scope.value

        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            container.repository.saveAiMessage(
                role = "user",
                content = question,
                scopeLabel = currentScope.label
            )
            _streamState.value = AskStreamState.Thinking

            try {
                val (sessions, segments, events) = container.repository.getLogBundle(currentScope)
                val activities = container.repository.getActivitiesForScope(currentScope)
                val settings = container.settingsRepository.getCurrent()
                val caps = HardwareProbe.probe(appContext)

                container.aiLogRepository.analyzeLogsStream(
                    question = question,
                    scope = currentScope,
                    sessions = sessions,
                    segments = segments,
                    events = events,
                    activities = activities,
                    capabilities = caps,
                    settings = settings
                ).collect { event ->
                    when (event) {
                        is AiStreamEvent.Thinking -> _streamState.value = AskStreamState.Thinking
                        is AiStreamEvent.Chunk -> _streamState.value = AskStreamState.Streaming(event.accumulatedText)
                        is AiStreamEvent.Completed -> {
                            container.repository.saveAiMessage(
                                role = "assistant",
                                content = event.fullText,
                                scopeLabel = currentScope.label
                            )
                            _streamState.value = AskStreamState.Idle
                        }
                        is AiStreamEvent.Failed -> {
                            _streamState.value = AskStreamState.Error(event.message, question)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _streamState.value = AskStreamState.Error(
                    e.localizedMessage ?: "AI analysis failed.",
                    question
                )
            }
        }
    }

    fun cancelActiveQuery() {
        activeJob?.cancel()
        _streamState.value = AskStreamState.Idle
    }

    fun retryLastError() {
        val err = _streamState.value as? AskStreamState.Error ?: return
        _streamState.value = AskStreamState.Idle
        submitQuestion(err.failedPrompt)
    }

    fun clearHistory() {
        viewModelScope.launch {
            container.repository.clearAiHistory()
            _streamState.value = AskStreamState.Idle
        }
    }
}
