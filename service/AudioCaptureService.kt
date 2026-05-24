package com.app.hearcue.service

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.app.hearcue.HearCueViewModel
import com.app.hearcue.R
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper

class AudioCaptureService : Service() {

    private var audioRecord: AudioRecord? = null
    private var isRecording = false
    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val audioBuffer = ByteArrayOutputStream()

    // Audio configuration - matching training
    private val sampleRate = 22050
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT
    private val bufferSizeInBytes = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat) * 2

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)  // Key fix!
        .build()
    private val serverUrl = "https://computing-agencies-aud-environment.trycloudflare.com/predict"

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service created")
        createNotificationChannel()
        createPredictionNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand: action=${intent?.action}")

        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_STOP -> stopRecording()
        }

        return START_NOT_STICKY
    }

    private fun startRecording() {
        if (isRecording) {
            Log.w(TAG, "Already recording")
            return
        }

        Log.d(TAG, "Starting recording service")
        startForeground()
        audioBuffer.reset()

        try {
            // Initialize AudioRecord
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSizeInBytes
            ).apply {
                if (state != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioRecord not initialized")
                    stopSelf()
                    return
                }
            }

            Log.d(TAG, "AudioRecord initialized: sampleRate=$sampleRate, bufferSize=$bufferSizeInBytes")

            // Start recording
            audioRecord?.startRecording()
            isRecording = true
            Log.d(TAG, "AudioRecord started recording")

            // Start audio capture coroutine
            serviceScope.launch {
                captureAudio()
            }

        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException: No RECORD_AUDIO permission", e)
            stopSelf()
        } catch (e: Exception) {
            Log.e(TAG, "Error starting recording", e)
            stopSelf()
        }
    }

    private fun stopRecording() {
        Log.d(TAG, "Stopping recording service")
        isRecording = false

        try {
            audioRecord?.apply {
                if (state == AudioRecord.STATE_INITIALIZED) {
                    stop()
                    Log.d(TAG, "AudioRecord stopped")
                }
                release()
                Log.d(TAG, "AudioRecord released")
            }
            audioRecord = null

            // Send audio to server for processing
            val audioBytes = audioBuffer.toByteArray()
            Log.d(TAG, "Captured ${audioBytes.size} bytes of audio")

            if (audioBytes.isNotEmpty()) {
                serviceScope.launch {
                    sendAudioToServer(audioBytes)
                }
            } else {
                Log.w(TAG, "No audio data captured")
                HearCueViewModel.getInstance()?.onProcessingComplete()
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error stopping recording", e)
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private suspend fun captureAudio() {
        val buffer = ShortArray(bufferSizeInBytes / 2)

        Log.d(TAG, "Starting audio capture loop")

        withContext(Dispatchers.IO) {
            while (isRecording && audioRecord != null) {
                try {
                    val samplesRead = audioRecord?.read(buffer, 0, buffer.size) ?: 0

                    if (samplesRead > 0) {
                        // Convert shorts to bytes and append to buffer
                        val bytes = shortArrayToByteArray(buffer.copyOf(samplesRead))
                        audioBuffer.write(bytes)
                    } else if (samplesRead < 0) {
                        Log.e(TAG, "Error reading audio: $samplesRead")
                    }

                } catch (e: Exception) {
                    Log.e(TAG, "Error in audio capture loop", e)
                    break
                }
            }
        }

        Log.d(TAG, "Audio capture loop ended")
    }

    private fun shortArrayToByteArray(shorts: ShortArray): ByteArray {
        val bytes = ByteArray(shorts.size * 2)
        for (i in shorts.indices) {
            bytes[i * 2] = (shorts[i].toInt() and 0xFF).toByte()
            bytes[i * 2 + 1] = ((shorts[i].toInt() shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private suspend fun sendAudioToServer(audioBytes: ByteArray) {
        withContext(Dispatchers.IO) {
            try {
                Log.d(TAG, "Sending ${audioBytes.size} bytes to server")

                val requestBody = audioBytes.toRequestBody("application/octet-stream".toMediaType())
                val request = Request.Builder()
                    .url(serverUrl)
                    .post(requestBody)
                    .build()

                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val responseBody = response.body?.string()
                        Log.d(TAG, "Server response: $responseBody")

                        responseBody?.let {
                            val json = JSONObject(it)
                            val prediction = json.getString("prediction")
                            val confidence = json.getDouble("confidence")

                            Log.d(TAG, "Prediction: $prediction, Confidence: $confidence")

                            // Update ViewModel
                            withContext(Dispatchers.Main) {
                                HearCueViewModel.getInstance()?.onPredictionReceived(prediction, confidence)
                            }

                            // Show notification
                            showPredictionNotification(prediction, confidence)
                            pulseFlashlight()
                        }
                    } else {
                        Log.e(TAG, "Server error: ${response.code}")
                        withContext(Dispatchers.Main) {
                            HearCueViewModel.getInstance()?.onProcessingComplete()
                        }
                    }
                }

            } catch (e: IOException) {
                Log.e(TAG, "Network error sending audio", e)
                withContext(Dispatchers.Main) {
                    HearCueViewModel.getInstance()?.onProcessingComplete()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error sending audio to server", e)
                withContext(Dispatchers.Main) {
                    HearCueViewModel.getInstance()?.onProcessingComplete()
                }
            } finally {
                stopSelf()
            }
        }
    }

    fun pulseFlashlight() {
        val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return

        // Turn on flashlight
        cameraManager.setTorchMode(cameraId, true)

        // Turn off after delay
        Handler(Looper.getMainLooper()).postDelayed({
            cameraManager.setTorchMode(cameraId, false)
        }, 200) // pulse for 200ms
    }

    private fun showPredictionNotification(prediction: String, confidence: Double) {
        val soundName = prediction.replace("_", " ")
            .split(" ")
            .joinToString(" ") { it.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() } }

        val confidencePercent = (confidence * 100).toInt()

        val notification = NotificationCompat.Builder(this, PREDICTION_CHANNEL_ID)
            .setContentTitle("🔊 Sound Detected: $soundName")
            .setContentText("Confidence: $confidencePercent%")
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(PREDICTION_NOTIFICATION_ID++, notification)
    }

    private fun startForeground() {
        val notification = createNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        Log.d(TAG, "Started foreground service")
    }

    private fun createNotification(): Notification {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("HearCue")
            .setContentText("Recording audio...")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "HearCue Audio Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 200)
                description = "Notification for HearCue audio capture service"
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
            Log.d(TAG, "Notification channel created")
        }
    }

    private fun createPredictionNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                PREDICTION_CHANNEL_ID,
                "Sound Predictions",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications for detected sounds"
                enableVibration(true)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
            Log.d(TAG, "Prediction notification channel created")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "Service destroyed")
        serviceScope.cancel()
    }

    companion object {
        private const val TAG = "AudioCaptureService"
        const val ACTION_START = "com.app.hearcue.START_RECORDING"
        const val ACTION_STOP = "com.app.hearcue.STOP_RECORDING"
        private const val NOTIFICATION_ID = 1001
        private var PREDICTION_NOTIFICATION_ID = 2000
        private const val CHANNEL_ID = "hearcue_audio_channel"
        private const val PREDICTION_CHANNEL_ID = "hearcue_predictions"
    }
}