package com.app.hearcue

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.app.hearcue.service.AudioCaptureService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PredictionResult(
    val prediction: String,
    val confidence: Double
)

class HearCueViewModel : ViewModel() {

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _predictionResult = MutableStateFlow<PredictionResult?>(null)
    val predictionResult: StateFlow<PredictionResult?> = _predictionResult.asStateFlow()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    fun startRecording(context: Context) {
        Log.d(TAG, "Starting recording")
        _isRecording.value = true
        _predictionResult.value = null

        val intent = Intent(context, AudioCaptureService::class.java).apply {
            action = AudioCaptureService.ACTION_START
        }
        context.startForegroundService(intent)
    }

    fun stopRecording(context: Context) {
        Log.d(TAG, "Stopping recording")
        _isRecording.value = false
        _isProcessing.value = true

        val intent = Intent(context, AudioCaptureService::class.java).apply {
            action = AudioCaptureService.ACTION_STOP
        }
        context.startService(intent)
    }

    fun onPredictionReceived(prediction: String, confidence: Double) {
        viewModelScope.launch {
            _predictionResult.value = PredictionResult(prediction, confidence)
            _isProcessing.value = false
            Log.d(TAG, "Prediction updated: $prediction ($confidence)")
        }
    }

    fun onProcessingComplete() {
        _isProcessing.value = false
    }

    companion object {
        private const val TAG = "HearCueViewModel"
        private var instance: HearCueViewModel? = null

        fun getInstance(): HearCueViewModel? = instance

        fun setInstance(viewModel: HearCueViewModel) {
            instance = viewModel
        }
    }
}