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
import android.content.res.Configuration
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
import android.provider.Settings
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yourname.subtap.MainActivity
import com.yourname.subtap.overlay.OverlaySubtitleController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

data class TranscriptHistoryItem(
    val id: Long,
    val english: String,
    val vietnamese: String
)

data class AudioCaptureState(
    val isCapturing: Boolean = false,
    val isOverlayVisible: Boolean = false,
    val activeSampleRate: Int = 0,
    val lastSampleRate: Int = 0,
    val currentDb: Float = -60f,
    val normalizedLevel: Float = 0f,
    val peakDb: Float = -60f,
    val hasDetectedAudio: Boolean = false,
    val elapsedSeconds: Int = 0,
    val recentLevels: List<Float> = emptyList(),
    val statusMessage: String = "Chưa bật thu âm nội bộ",
    val sttStatus: String = "Chưa bật nhận diện giọng nói",
    val errorMessage: String? = null
)

/** Kênh trạng thái chung giữa AudioCaptureService, cửa sổ nổi và giao diện Compose. */
object AudioCaptureHub {
    private val _state = MutableStateFlow(AudioCaptureState())
    val state: StateFlow<AudioCaptureState> = _state.asStateFlow()

    private val _liveSubtitle = MutableStateFlow(LiveSubtitleState())
    val liveSubtitle: StateFlow<LiveSubtitleState> = _liveSubtitle.asStateFlow()

    private val _history = MutableStateFlow<List<TranscriptHistoryItem>>(emptyList())
    val history: StateFlow<List<TranscriptHistoryItem>> = _history.asStateFlow()
    private var nextHistoryId = 1L

    private val _speechEvents = MutableSharedFlow<SpeechEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val speechEvents: SharedFlow<SpeechEvent> = _speechEvents.asSharedFlow()

    fun emitSpeech(event: SpeechEvent) {
        _speechEvents.tryEmit(event)
    }

    fun updateLiveSubtitle(subtitle: LiveSubtitleState) {
        _liveSubtitle.value = subtitle
    }

    fun addHistoryItem(english: String): Long {
        val id = nextHistoryId++
        _history.update { prev ->
            (listOf(TranscriptHistoryItem(id, english, "")) + prev).take(20)
        }
        return id
    }

    fun updateHistoryTranslation(id: Long, vietnamese: String) {
        _history.update { list ->
            list.map { item ->
                if (item.id == id) item.copy(vietnamese = vietnamese) else item
            }
        }
    }

    fun clearHistory() {
        _history.value = emptyList()
    }

    fun setOverlayVisible(visible: Boolean) {
        _state.update { it.copy(isOverlayVisible = visible) }
    }

    fun setSttStatus(text: String) {
        _state.update { it.copy(sttStatus = text) }
    }

    fun setMessage(message: String) {
        _state.update { it.copy(statusMessage = message, errorMessage = null) }
    }

    fun setError(message: String) {
        _state.update {
            it.copy(
                isCapturing = false,
                isOverlayVisible = false,
                statusMessage = message,
                errorMessage = message
            )
        }
    }

    fun markStarting() {
        _state.value = AudioCaptureState(
            isCapturing = true,
            isOverlayVisible = false,
            statusMessage = "Đang khởi tạo luồng thu âm nội bộ...",
            sttStatus = "Đang kiểm tra mô hình Vosk...",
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
                lastSampleRate = sampleRate,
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
            val rateNote = if (prev.lastSampleRate > 0) " (${prev.lastSampleRate} Hz)" else ""
            val finalMessage = message ?: if (prev.hasDetectedAudio) {
                "Đã dừng$rateNote • Đỉnh vừa thu: ${prev.peakDb.toInt()} dB"
            } else {
                "Đã dừng$rateNote • Chưa ghi nhận âm thanh nào"
            }
            prev.copy(
                isCapturing = false,
                isOverlayVisible = false,
                currentDb = -60f,
                normalizedLevel = 0f,
                statusMessage = finalMessage
            )
        }
    }
}

/** Đưa luồng PCM bất kỳ tần số nào về chuẩn 16 kHz, 16-bit mono little-endian cho Vosk. */
private class PcmResamplerTo16k(private val srcRate: Int) {
    private var remainderCount = 0
    private val remainder = IntArray(3)
    private var phase = 0.0
    private var lastSample = 0.0
    private val step = srcRate.toDouble() / 16000.0

    fun toLittleEndian16k(input: ShortArray, inputCount: Int): ByteArray {
        if (inputCount <= 0) return ByteArray(0)
        return when (srcRate) {
            16000 -> shortsToBytes(input, inputCount)
            48000 -> downsample48To16(input, inputCount)
            else -> resampleLinear(input, inputCount)
        }
    }

    private fun downsample48To16(input: ShortArray, inputCount: Int): ByteArray {
        val totalSamples = remainderCount + inputCount
        val outCount = totalSamples / 3
        val outBytes = ByteArray(outCount * 2)

        var idx = 0
        var rIdx = 0
        var outIdx = 0

        fun nextSample(): Int {
            return if (rIdx < remainderCount) {
                remainder[rIdx++]
            } else {
                input[idx++].toInt()
            }
        }

        while (outIdx < outCount) {
            val avg = (nextSample() + nextSample() + nextSample()) / 3
            val clamped = avg.coerceIn(-32768, 32767)
            outBytes[outIdx * 2] = (clamped and 0xFF).toByte()
            outBytes[outIdx * 2 + 1] = ((clamped ushr 8) and 0xFF).toByte()
            outIdx++
        }

        var left = 0
        while (idx < inputCount && left < 3) {
            remainder[left++] = input[idx++].toInt()
        }
        remainderCount = left
        return outBytes
    }

    private fun resampleLinear(input: ShortArray, inputCount: Int): ByteArray {
        val estimatedOut = ((inputCount / step).toInt() + 2).coerceAtLeast(1)
        val tempOut = ShortArray(estimatedOut)
        var outLen = 0
        var pos = phase

        while (pos < inputCount) {
            val idx0 = pos.toInt()
            val frac = pos - idx0
            val s0 = if (idx0 == 0) lastSample else input[idx0 - 1].toDouble()
            val s1 = input[idx0].toDouble()
            val interpolated = s0 + (s1 - s0) * frac
            if (outLen < tempOut.size) {
                tempOut[outLen++] = interpolated.toInt().coerceIn(-32768, 32767).toShort()
            }
            pos += step
        }

        phase = pos - inputCount
        lastSample = input[inputCount - 1].toDouble()
        return shortsToBytes(tempOut, outLen)
    }

    private fun shortsToBytes(samples: ShortArray, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }
}

class AudioCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    @Volatile
    private var activeRecord: AudioRecord? = null
    @Volatile
    private var isCapturing = false
    @Volatile
    private var sessionCounter = 0L

    private var captureThread: Thread? = null
    private var sttThread: Thread? = null
    private val sttQueue = ArrayBlockingQueue<ByteArray>(50)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var translator: OfflineEnViTranslator
    private lateinit var liveController: LiveSubtitleController
    private lateinit var overlayController: OverlaySubtitleController
    private val wordCache = mutableMapOf<String, String>()

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var isCleanedUp = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCapture("Hệ thống hoặc người dùng đã dừng chia sẻ âm thanh.")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        translator = OfflineEnViTranslator()
        serviceScope.launch { translator.ensureModelDownloaded() }

        liveController = LiveSubtitleController(
            scope = serviceScope,
            translateEnToVi = { text -> translator.translate(text) }
        )

        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.US)
                isTtsReady = res != TextToSpeech.LANG_MISSING_DATA &&
                    res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }

        overlayController = OverlaySubtitleController(
            context = applicationContext,
            onLookupStart = { liveController.freezeForWordLookup() },
            onLookupEnd = { liveController.resumeLive() },
            onTranslateWord = { word, onResult ->
                val cached = wordCache[word]
                if (!cached.isNullOrBlank()) {
                    onResult(cached)
                } else {
                    serviceScope.launch {
                        if (translator.modelStatus.value !is ModelStatus.Ready) {
                            translator.ensureModelDownloaded()
                        }
                        val translated = translator.translate(word)
                        if (translated.isNotBlank()) {
                            wordCache[word] = translated
                            onResult(translated)
                        } else {
                            onResult(null)
                        }
                    }
                }
            },
            onSpeakWord = { word ->
                if (isTtsReady && word.isNotBlank()) {
                    tts?.speak(word, TextToSpeech.QUEUE_FLUSH, null, "subtap_overlay_word")
                }
            },
            onTogglePause = {
                liveController.setManualPaused(!liveController.uiState.value.isManuallyPaused)
            },
            onCloseAndStop = {
                stopCapture()
            }
        )

        // Đồng bộ trạng thái phụ đề live sang cả cửa sổ nổi và màn hình chính
        serviceScope.launch {
            liveController.uiState.collect { state ->
                AudioCaptureHub.updateLiveSubtitle(state)
                overlayController.renderSubtitle(state)
            }
        }

        // Lắng nghe chữ nhận diện từ Vosk trên Main thread
        serviceScope.launch {
            AudioCaptureHub.speechEvents.collect { event ->
                when (event) {
                    is SpeechEvent.Partial -> liveController.onPartialSpeech(event.text)
                    is SpeechEvent.Final -> {
                        liveController.onFinalSpeech(event.text)
                        val itemId = AudioCaptureHub.addHistoryItem(event.text)
                        launch {
                            if (translator.modelStatus.value is ModelStatus.Ready) {
                                val vi = translator.translate(event.text)
                                if (vi.isNotBlank()) {
                                    AudioCaptureHub.updateHistoryTranslation(itemId, vi)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlayController.isInitialized) {
            overlayController.onConfigurationChanged()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_OVERLAY -> {
                if (isCapturing) {
                    if (overlayController.isVisible) {
                        overlayController.hide()
                        AudioCaptureHub.setOverlayVisible(false)
                    } else if (Settings.canDrawOverlays(this)) {
                        overlayController.show()
                        AudioCaptureHub.setOverlayVisible(overlayController.isVisible)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_SET_PAUSED -> {
                if (isCapturing) {
                    val paused = intent.getBooleanExtra(EXTRA_PAUSED, false)
                    liveController.setManualPaused(paused)
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val showOverlay = intent.getBooleanExtra(EXTRA_SHOW_OVERLAY, true)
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

                startCapture(resultCode, resultData, showOverlay)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        performFinalCleanup()
        super.onDestroy()
    }

    private fun startCapture(resultCode: Int, resultData: Intent, showOverlay: Boolean) {
        if (isCapturing) {
            stopActiveStreamsOnly()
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

        try {
            val notification = buildNotification("Đang chuẩn bị nghe & dịch nội bộ...")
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

        val mySession = ++sessionCounter
        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        sttQueue.clear()
        liveController.reset()
        serviceScope.launch { translator.ensureModelDownloaded() }

        isCapturing = true
        AudioCaptureHub.markStarting()

        if (showOverlay && Settings.canDrawOverlays(this)) {
            overlayController.show()
            AudioCaptureHub.setOverlayVisible(true)
        } else {
            AudioCaptureHub.setOverlayVisible(false)
        }

        val modelDir = VoskModelManager.resolveModelDir(applicationContext)
        if (modelDir != null) {
            sttThread = thread(start = true, name = "SubTapVoskStt") {
                runSttLoop(modelDir, mySession)
            }
        } else {
            AudioCaptureHub.setSttStatus("Chưa tải mô hình Vosk EN — đang chỉ đo âm lượng")
        }

        val useStt = modelDir != null
        captureThread = thread(start = true, name = "SubTapAudioCapture") {
            runCaptureLoop(projection, mySession, useStt)
        }
    }

    private fun runSttLoop(modelDir: File, mySession: Long) {
        if (sessionCounter == mySession) {
            AudioCaptureHub.setSttStatus("Đang nạp mô hình Vosk EN...")
        }
        val recognizer = try {
            VoskStreamRecognizer(modelDir)
        } catch (e: Exception) {
            if (sessionCounter == mySession) {
                AudioCaptureHub.setSttStatus(
                    "Lỗi nạp mô hình Vosk: ${e.localizedMessage ?: "không rõ"}"
                )
            }
            return
        }

        try {
            if (sessionCounter == mySession) {
                AudioCaptureHub.setSttStatus("Đang nhận diện giọng nói tiếng Anh trực tiếp")
            }
            while ((isCapturing && sessionCounter == mySession) || sttQueue.isNotEmpty()) {
                val chunk = sttQueue.poll(120L, TimeUnit.MILLISECONDS) ?: continue
                if (chunk.isEmpty()) {
                    if (!isCapturing || sessionCounter != mySession) break
                    continue
                }
                recognizer.processPcm16k(chunk) { event ->
                    AudioCaptureHub.emitSpeech(event)
                }
            }
            recognizer.flush { event ->
                AudioCaptureHub.emitSpeech(event)
            }
            if (sessionCounter == mySession && !isCapturing) {
                AudioCaptureHub.setSttStatus("Đã dừng nhận diện • Đã chốt các từ cuối")
            }
        } catch (e: Exception) {
            if (sessionCounter == mySession) {
                AudioCaptureHub.setSttStatus(
                    "Lỗi nhận diện Vosk: ${e.localizedMessage ?: "bị gián đoạn"}"
                )
            }
        } finally {
            recognizer.close()
        }
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop(
        projection: MediaProjection,
        mySession: Long,
        feedToStt: Boolean
    ) {
        val config = try {
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        } catch (e: Exception) {
            mainHandler.post {
                if (sessionCounter == mySession) {
                    AudioCaptureHub.setError("Thiết bị không hỗ trợ thu âm nội bộ: ${e.localizedMessage}")
                    stopCapture()
                }
            }
            return
        }

        val chosen = tryCreateAudioRecord(config, 16000) ?: tryCreateAudioRecord(config, 48000)
        if (chosen == null) {
            mainHandler.post {
                if (sessionCounter == mySession) {
                    AudioCaptureHub.setError(
                        "Không mở được AudioRecord nội bộ trên máy này (16 kHz & 48 kHz đều thất bại)."
                    )
                    stopCapture()
                }
            }
            return
        }

        val (record, sampleRate) = chosen
        val resampler = PcmResamplerTo16k(sampleRate)
        activeRecord = record

        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                mainHandler.post {
                    if (sessionCounter == mySession) {
                        AudioCaptureHub.setError("AudioRecord không chuyển sang trạng thái đang thu.")
                        stopCapture()
                    }
                }
                return
            }

            val chunkShorts = ShortArray(sampleRate / 10)
            val startTimeMs = System.currentTimeMillis()
            var lastNotificationSec = -1
            var maxDbInWindow = -60f

            while (isCapturing && sessionCounter == mySession) {
                val readCount = record.read(
                    chunkShorts,
                    0,
                    chunkShorts.size,
                    AudioRecord.READ_BLOCKING
                )
                if (readCount > 0) {
                    if (feedToStt) {
                        val pcm16k = resampler.toLittleEndian16k(chunkShorts, readCount)
                        if (pcm16k.isNotEmpty()) {
                            if (sttQueue.remainingCapacity() == 0) {
                                sttQueue.poll()
                            }
                            sttQueue.offer(pcm16k)
                        }
                    }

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
                        val noteText = if (feedToStt) {
                            "Đang nghe & dịch Live (${elapsedSec}s) • Đỉnh: ${maxDbInWindow.toInt()} dB"
                        } else if (maxDbInWindow > -45f) {
                            "Đang thu âm ($sampleRate Hz) • Đỉnh: ${maxDbInWindow.toInt()} dB"
                        } else {
                            "Đang nghe âm thanh từ app khác (${elapsedSec}s)..."
                        }
                        updateNotification(noteText)
                    }
                } else if (readCount < 0 && isCapturing && sessionCounter == mySession) {
                    mainHandler.post {
                        if (sessionCounter == mySession) {
                            AudioCaptureHub.setError("Luồng AudioRecord bị gián đoạn (mã lỗi $readCount).")
                            stopCapture()
                        }
                    }
                    break
                }
            }
        } catch (e: Exception) {
            if (isCapturing && sessionCounter == mySession) {
                mainHandler.post {
                    if (sessionCounter == mySession) {
                        AudioCaptureHub.setError("Lỗi khi đọc âm thanh: ${e.localizedMessage ?: "không rõ"}")
                        stopCapture()
                    }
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

    private fun stopActiveStreamsOnly() {
        isCapturing = false
        sttQueue.offer(ByteArray(0))

        runCatching { activeRecord?.stop() }
        activeRecord = null

        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
    }

    private fun stopCapture(customMessage: String? = null) {
        val wasCapturing = isCapturing
        val stoppingSession = sessionCounter
        val worker = sttThread
        stopActiveStreamsOnly()

        if (::overlayController.isInitialized) {
            overlayController.hide()
        }
        AudioCaptureHub.setOverlayVisible(false)

        if (customMessage != null) {
            AudioCaptureHub.setError(customMessage)
        } else if (wasCapturing) {
            AudioCaptureHub.markStopped()
        }

        // Cho phép luồng Vosk chốt nốt vài từ cuối (~500 ms) trước khi đóng Service
        if (worker != null && worker.isAlive) {
            thread(start = true, name = "SubTapFlushStop") {
                runCatching { worker.join(550L) }
                mainHandler.post {
                    if (sessionCounter == stoppingSession && !isCapturing) {
                        stopForegroundAndSelf()
                    }
                }
            }
        } else {
            stopForegroundAndSelf()
        }
    }

    private fun stopForegroundAndSelf() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun performFinalCleanup() {
        if (isCleanedUp) return
        isCleanedUp = true
        stopActiveStreamsOnly()
        if (::overlayController.isInitialized) {
            overlayController.hide()
        }
        serviceScope.cancel()
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        isTtsReady = false
        if (::translator.isInitialized) {
            translator.close()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Thu âm & phụ đề nổi SubTap",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Hiển thị trạng thái khi SubTap đang nghe và dịch phụ đề nổi"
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

        val toggleOverlayIntent = Intent(this, AudioCaptureService::class.java).apply {
            action = ACTION_TOGGLE_OVERLAY
        }
        val toggleOverlayPending = PendingIntent.getService(
            this,
            2,
            toggleOverlayIntent,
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
            .setContentTitle("SubTap Live")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_view, "Ẩn/Hiện sub", toggleOverlayPending)
            .addAction(android.R.drawable.ic_media_pause, "Dừng", stopPending)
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
        private const val ACTION_TOGGLE_OVERLAY = "com.yourname.subtap.action.TOGGLE_OVERLAY"
        private const val ACTION_SET_PAUSED = "com.yourname.subtap.action.SET_PAUSED"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val EXTRA_SHOW_OVERLAY = "extra_show_overlay"
        private const val EXTRA_PAUSED = "extra_paused"

        fun start(context: Context, resultCode: Int, data: Intent, showOverlay: Boolean) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_SHOW_OVERLAY, showOverlay)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun toggleOverlay(context: Context) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_TOGGLE_OVERLAY
            }
            runCatching { context.startService(intent) }
        }

        fun setManualPaused(context: Context, paused: Boolean) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_SET_PAUSED
                putExtra(EXTRA_PAUSED, paused)
            }
            runCatching { context.startService(intent) }
        }
    }
}
