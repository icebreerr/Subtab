package com.yourname.subtap.engine

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yourname.subtap.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

data class AudioCaptureState(
    val isCapturing: Boolean = false,
    val activeSampleRate: Int = 0,
    val currentDb: Float = -60f,
    val normalizedLevel: Float = 0f,
    val peakDb: Float = -60f,
    val hasDetectedAudio: Boolean = false,
    val elapsedSeconds: Int = 0,
    val recentLevels: List<Float> = emptyList(),
    val statusMessage: String = "Chưa bật thu âm nội bộ",
    val errorMessage: String? = null
)

/** Kênh trạng thái chung giữa AudioCaptureService và giao diện Compose. */
object AudioCaptureHub {
    private val _state = MutableStateFlow(AudioCaptureState())
    val state: StateFlow<AudioCaptureState> = _state.asStateFlow()

    fun setMessage(message: String) {
        _state.update { it.copy(statusMessage = message, errorMessage = null) }
    }

    fun setError(message: String) {
        _state.update {
            it.copy(
                isCapturing = false,
                statusMessage = message,
                errorMessage = message
            )
        }
    }

    fun markStarting() {
        _state.value = AudioCaptureState(
            isCapturing = true,
            statusMessage = "Đang khởi tạo luồng thu âm nội bộ...",
            errorMessage = null
        )
    }

    fun updateMeter(
        sampleRate: Int,
        db: Float,
        level: Float,
        elapsedSeconds: Int
    ) {
        _state.update { prev ->
            val newPeak = maxOf(prev.peakDb, db)
            val heardAudio = prev.hasDetectedAudio || newPeak > -45f
            val status = if (heardAudio) {
                "Đang thu tốt ($sampleRate Hz) • Đỉnh: ${newPeak.toInt()} dB"
            } else {
                "Đang nghe nhưng chưa thấy âm thanh ($sampleRate Hz)..."
            }
            prev.copy(
                isCapturing = true,
                activeSampleRate = sampleRate,
                currentDb = db,
                normalizedLevel = level,
                peakDb = newPeak,
                hasDetectedAudio = heardAudio,
                elapsedSeconds = elapsedSeconds,
                recentLevels = (prev.recentLevels + level).takeLast(24),
                statusMessage = status,
                errorMessage = null
            )
        }
    }

    fun markStopped(message: String? = null) {
        _state.update { prev ->
            val finalMessage = message ?: if (prev.hasDetectedAudio) {
                "Đã dừng • Đỉnh vừa thu: ${prev.peakDb.toInt()} dB"
            } else {
                "Đã dừng • Chưa ghi nhận âm thanh nào"
            }
            prev.copy(
                isCapturing = false,
                currentDb = -60f,
                normalizedLevel = 0f,
                statusMessage = finalMessage
            )
        }
    }
}

class AudioCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    @Volatile
    private var activeRecord: AudioRecord? = null
    @Volatile
    private var isCapturing = false
    private var captureThread: Thread? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCapture("Hệ thống hoặc người dùng đã dừng chia sẻ âm thanh.")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    AudioCaptureHub.setError("Không nhận được quyền thu âm nội bộ từ hệ thống.")
                    stopSelf()
                    return START_NOT_STICKY
                }

                startCapture(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (isCapturing || mediaProjection != null) {
            stopCapture()
        }
        super.onDestroy()
    }

    private fun startCapture(resultCode: Int, resultData: Intent) {
        if (isCapturing) {
            stopCapture()
        }

        val hasAudioPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAudioPermission) {
            AudioCaptureHub.setError("Thiếu quyền Ghi âm (micro) để bật thu âm nội bộ.")
            stopSelf()
            return
        }

        // Bắt buộc gọi startForeground(mediaProjection) TRƯỚC khi gọi getMediaProjection trên Android 14+
        try {
            val notification = buildNotification("Đang chuẩn bị thu âm nội bộ...")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            AudioCaptureHub.setError(
                "Không thể chạy dịch vụ nền: ${e.localizedMessage ?: "Lỗi quyền MediaProjection"}"
            )
            stopSelf()
            return
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            AudioCaptureHub.setError(
                "Không khởi tạo được MediaProjection: ${e.localizedMessage ?: "lỗi hệ thống"}"
            )
            stopCapture()
            return
        }

        if (projection == null) {
            AudioCaptureHub.setError("MediaProjection trả về rỗng. Hãy thử cấp quyền lại.")
            stopCapture()
            return
        }

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        isCapturing = true
        AudioCaptureHub.markStarting()

        captureThread = thread(start = true, name = "SubTapAudioCapture") {
            runCaptureLoop(projection)
        }
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop(projection: MediaProjection) {
        val config = try {
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        } catch (e: Exception) {
            mainHandler.post {
                AudioCaptureHub.setError("Thiết bị không hỗ trợ cấu hình thu âm nội bộ: ${e.localizedMessage}")
                stopCapture()
            }
            return
        }

        // Ưu tiên 16 kHz (chuẩn đầu vào cho Vosk/Whisper ở Chặng 4); nếu HAL máy từ chối thì fallback 48 kHz
        val chosen = tryCreateAudioRecord(config, 16000) ?: tryCreateAudioRecord(config, 48000)
        if (chosen == null) {
            mainHandler.post {
                AudioCaptureHub.setError(
                    "Không mở được AudioRecord nội bộ trên máy này (16 kHz & 48 kHz đều thất bại)."
                )
                stopCapture()
            }
            return
        }

        val (record, sampleRate) = chosen
        activeRecord = record

        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                mainHandler.post {
                    AudioCaptureHub.setError("AudioRecord không chuyển sang trạng thái đang thu.")
                    stopCapture()
                }
                return
            }

            // Đọc từng mảnh ~100 ms để thanh âm lượng mượt (~10 lần/giây)
            val chunkShorts = ShortArray(sampleRate / 10)
            val startTimeMs = System.currentTimeMillis()
            var lastNotificationSec = -1
            var maxDbInWindow = -60f

            while (isCapturing) {
                val readCount = record.read(
                    chunkShorts,
                    0,
                    chunkShorts.size,
                    AudioRecord.READ_BLOCKING
                )
                if (readCount > 0) {
                    // Chặng 4 sẽ đẩy luồng PCM 16 kHz này thẳng sang Vosk Recognizer
                    var sumSq = 0.0
                    for (i in 0 until readCount) {
                        val normalizedSample = chunkShorts[i].toDouble() / 32768.0
                        sumSq += normalizedSample * normalizedSample
                    }
                    val rms = sqrt(sumSq / readCount)
                    val db = if (rms > 1e-5) {
                        (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f)
                    } else {
                        -60f
                    }
                    val level = ((db + 60f) / 60f).coerceIn(0f, 1f)
                    val elapsedSec = ((System.currentTimeMillis() - startTimeMs) / 1000L).toInt()
                    maxDbInWindow = maxOf(maxDbInWindow, db)

                    AudioCaptureHub.updateMeter(
                        sampleRate = sampleRate,
                        db = db,
                        level = level,
                        elapsedSeconds = elapsedSec
                    )

                    if (elapsedSec != lastNotificationSec) {
                        lastNotificationSec = elapsedSec
                        val noteText = if (maxDbInWindow > -45f) {
                            "Đang thu âm ($sampleRate Hz) • Đỉnh: ${maxDbInWindow.toInt()} dB"
                        } else {
                            "Đang nghe âm thanh từ app khác (${elapsedSec}s)..."
                        }
                        updateNotification(noteText)
                    }
                } else if (readCount < 0 && isCapturing) {
                    mainHandler.post {
                        AudioCaptureHub.setError("Luồng AudioRecord bị gián đoạn (mã lỗi $readCount).")
                        stopCapture()
                    }
                    break
                }
            }
        } catch (e: Exception) {
            if (isCapturing) {
                mainHandler.post {
                    AudioCaptureHub.setError("Lỗi khi đọc âm thanh: ${e.localizedMessage ?: "không rõ"}")
                    stopCapture()
                }
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            if (activeRecord === record) {
                activeRecord = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryCreateAudioRecord(
        config: AudioPlaybackCaptureConfiguration,
        sampleRate: Int
    ): Pair<AudioRecord, Int>? {
        val minBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val targetBytes = maxOf(
            if (minBytes > 0) minBytes * 2 else 6400,
            (sampleRate / 5) * 2
        )
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(targetBytes)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (_: Exception) {
            return null
        }
        return if (record.state == AudioRecord.STATE_INITIALIZED) {
            record to sampleRate
        } else {
            runCatching { record.release() }
            null
        }
    }

    private fun stopCapture(customMessage: String? = null) {
        val wasCapturing = isCapturing
        isCapturing = false

        runCatching { activeRecord?.stop() }
        activeRecord = null

        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }

        if (customMessage != null) {
            AudioCaptureHub.setError(customMessage)
        } else if (wasCapturing) {
            AudioCaptureHub.markStopped()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Thu âm nội bộ SubTap",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Hiển thị trạng thái khi SubTap đang thu âm thanh từ ứng dụng khác"
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, AudioCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("SubTap đang thu âm nội bộ")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_media_pause, "Dừng thu", stopPending)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val CHANNEL_ID = "subtap_audio_capture"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START = "com.yourname.subtap.action.START_CAPTURE"
        private const val ACTION_STOP = "com.yourname.subtap.action.STOP_CAPTURE"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
