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
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.yourname.subtap.MainActivity
import com.yourname.subtap.data.VocabRepository
import com.yourname.subtap.overlay.BilingualChatItem
import com.yourname.subtap.overlay.OverlaySubtitleController
import com.yourname.subtap.overlay.ZaloBilingualOverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class CaptureMode {
    LIVE_SUB,
    ZALO_SCREEN
}

data class TranscriptHistoryItem(
    val id: Long,
    val english: String,
    val vietnamese: String
)

data class AudioCaptureState(
    val isCapturing: Boolean = false,
    val activeMode: CaptureMode = CaptureMode.LIVE_SUB,
    val isOverlayVisible: Boolean = false,
    val activeSampleRate: Int = 0,
    val lastSampleRate: Int = 0,
    val currentDb: Float = -60f,
    val normalizedLevel: Float = 0f,
    val peakDb: Float = -60f,
    val hasDetectedAudio: Boolean = false,
    val elapsedSeconds: Int = 0,
    val recentLevels: List<Float> = emptyList(),
    val statusMessage: String = "Chưa bật thu âm / quét màn hình",
    val sttStatus: String = "Chưa bật nhận diện giọng nói",
    val errorMessage: String? = null
)

private data class OcrLineBox(
    val text: String,
    val box: Rect
)

private data class CachedTranslation(
    val text: String,
    val isAiSmooth: Boolean
)

private suspend fun Task<Text>.awaitOcrText(): Text = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { e ->
        if (cont.isActive) cont.resumeWithException(e)
    }
    addOnCanceledListener { if (cont.isActive) cont.cancel() }
}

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

    fun markStarting(mode: CaptureMode) {
        _state.value = AudioCaptureState(
            isCapturing = true,
            activeMode = mode,
            isOverlayVisible = false,
            statusMessage = if (mode == CaptureMode.ZALO_SCREEN) {
                "Đang bật dịch màn hình 2 chiều trên mọi ứng dụng..."
            } else {
                "Đang khởi tạo luồng thu âm nội bộ..."
            },
            sttStatus = if (mode == CaptureMode.ZALO_SCREEN) {
                "Chế độ dịch màn hình 2 chiều (toàn màn hình)"
            } else {
                "Đang kiểm tra mô hình Vosk..."
            },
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

    fun updateZaloScanStatus(messageCount: Int, elapsedSeconds: Int) {
        _state.update { prev ->
            prev.copy(
                isCapturing = true,
                activeMode = CaptureMode.ZALO_SCREEN,
                elapsedSeconds = elapsedSeconds,
                statusMessage = if (messageCount > 0) {
                    "Đang dịch $messageCount tin nhắn/bình luận (${elapsedSeconds}s)"
                } else {
                    "Đang chờ nội dung trên Zalo, Facebook, TikTok... (${elapsedSeconds}s)"
                },
                errorMessage = null
            )
        }
    }

    fun markStopped(message: String? = null) {
        _state.update { prev ->
            val finalMessage = message ?: if (prev.activeMode == CaptureMode.ZALO_SCREEN) {
                "Đã dừng dịch màn hình song ngữ"
            } else {
                val rateNote = if (prev.lastSampleRate > 0) " (${prev.lastSampleRate} Hz)" else ""
                if (prev.hasDetectedAudio) {
                    "Đã dừng$rateNote • Đỉnh vừa thu: ${prev.peakDb.toInt()} dB"
                } else {
                    "Đã dừng$rateNote • Chưa ghi nhận âm thanh nào"
                }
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
            return if (rIdx < remainderCount) remainder[rIdx++] else input[idx++].toInt()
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
    private var activeMode = CaptureMode.LIVE_SUB
    @Volatile
    private var sessionCounter = 0L

    private var captureThread: Thread? = null
    private var sttThread: Thread? = null
    private val sttQueue = ArrayBlockingQueue<ByteArray>(50)

    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var zaloScanJob: Job? = null
    @Volatile
    private var isZaloPaused = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var translator: OfflineEnViTranslator
    private lateinit var liveController: LiveSubtitleController
    private lateinit var overlayController: OverlaySubtitleController
    private lateinit var zaloOverlayController: ZaloBilingualOverlayController
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private val wordCache = mutableMapOf<String, String>()
    private val screenTransCache = LinkedHashMap<String, CachedTranslation>()

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var isCleanedUp = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCapture("Hệ thống hoặc người dùng đã dừng chia sẻ màn hình.")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        VocabRepository.init(applicationContext)
        TranslationConfigHub.init(applicationContext)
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
            onSpeakWord = { word -> speakEnglish(word) },
            onToggleSaveWord = { item -> VocabRepository.toggleSave(applicationContext, item) },
            isWordSaved = { key -> VocabRepository.isSaved(key) },
            onTogglePause = {
                liveController.setManualPaused(!liveController.uiState.value.isManuallyPaused)
            },
            onCloseAndStop = { stopCapture() }
        )

        zaloOverlayController = ZaloBilingualOverlayController(
            context = applicationContext,
            onSpeakEnglish = { text -> speakEnglish(text) },
            onTogglePause = {
                isZaloPaused = !isZaloPaused
                zaloOverlayController.setPaused(isZaloPaused)
            },
            onCloseAndStop = { stopCapture() }
        )

        serviceScope.launch {
            liveController.uiState.collect { state ->
                AudioCaptureHub.updateLiveSubtitle(state)
                if (activeMode == CaptureMode.LIVE_SUB) {
                    overlayController.renderSubtitle(state)
                }
            }
        }

        serviceScope.launch {
            AudioCaptureHub.speechEvents.collect { event ->
                if (activeMode != CaptureMode.LIVE_SUB) return@collect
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

    private fun speakEnglish(text: String) {
        if (isTtsReady && text.isNotBlank()) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "subtap_service_tts")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlayController.isInitialized) {
            overlayController.onConfigurationChanged()
        }
        if (::zaloOverlayController.isInitialized) {
            zaloOverlayController.onConfigurationChanged()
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
                    if (activeMode == CaptureMode.ZALO_SCREEN) {
                        if (zaloOverlayController.isVisible) {
                            zaloOverlayController.hide()
                            AudioCaptureHub.setOverlayVisible(false)
                        } else if (Settings.canDrawOverlays(this)) {
                            zaloOverlayController.show()
                            AudioCaptureHub.setOverlayVisible(zaloOverlayController.isVisible)
                        }
                    } else {
                        if (overlayController.isVisible) {
                            overlayController.hide()
                            AudioCaptureHub.setOverlayVisible(false)
                        } else if (Settings.canDrawOverlays(this)) {
                            overlayController.show()
                            AudioCaptureHub.setOverlayVisible(overlayController.isVisible)
                        }
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_SET_PAUSED -> {
                if (isCapturing && activeMode == CaptureMode.LIVE_SUB) {
                    val paused = intent.getBooleanExtra(EXTRA_PAUSED, false)
                    liveController.setManualPaused(paused)
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val showOverlay = intent.getBooleanExtra(EXTRA_SHOW_OVERLAY, true)
                val modeName = intent.getStringExtra(EXTRA_MODE) ?: CaptureMode.LIVE_SUB.name
                val mode = runCatching { CaptureMode.valueOf(modeName) }.getOrDefault(CaptureMode.LIVE_SUB)

                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    AudioCaptureHub.setError("Không nhận được quyền chia sẻ màn hình từ hệ thống.")
                    stopSelf()
                    return START_NOT_STICKY
                }

                startCapture(resultCode, resultData, showOverlay, mode)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        performFinalCleanup()
        super.onDestroy()
    }

    private fun startCapture(
        resultCode: Int,
        resultData: Intent,
        showOverlay: Boolean,
        mode: CaptureMode
    ) {
        if (isCapturing) {
            stopActiveStreamsOnly()
            overlayController.hide()
            zaloOverlayController.hide()
        }

        if (mode == CaptureMode.LIVE_SUB) {
            val hasAudioPermission = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasAudioPermission) {
                AudioCaptureHub.setError("Thiếu quyền Ghi âm (micro) để bật thu âm nội bộ.")
                stopSelf()
                return
            }
        }

        try {
            val initialTitle = if (mode == CaptureMode.ZALO_SCREEN) {
                "Đang bật dịch song ngữ 2 chiều (mọi app)..."
            } else {
                "Đang chuẩn bị nghe & dịch nội bộ..."
            }
            val notification = buildNotification(initialTitle, mode)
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
        activeMode = mode
        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        serviceScope.launch { translator.ensureModelDownloaded() }
        isCapturing = true
        AudioCaptureHub.markStarting(mode)

        if (mode == CaptureMode.ZALO_SCREEN) {
            startScreenBilingualPipeline(projection, mySession)
        } else {
            startLiveSubPipeline(projection, mySession, showOverlay)
        }
    }

    // ==================== CHẾ ĐỘ 1: DỊCH MÀN HÌNH 2 CHIỀU TRÊN MỌI APP ====================

    @SuppressLint("WrongConstant")
    private fun startScreenBilingualPipeline(projection: MediaProjection, mySession: Long) {
        if (!Settings.canDrawOverlays(this)) {
            AudioCaptureHub.setError("Cần bật quyền Hiển thị trên ứng dụng khác (Overlay) để hiện bảng song ngữ.")
            stopCapture()
            return
        }

        val (screenW, screenH) = getScreenSize()
        val scale = if (screenW > 720) 720f / screenW else 1f
        val capW = (screenW * scale).roundToInt().coerceAtLeast(360)
        val capH = (screenH * scale).roundToInt().coerceAtLeast(640)
        val capDpi = (resources.displayMetrics.densityDpi * scale).roundToInt().coerceAtLeast(160)

        val reader = try {
            ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        } catch (e: Exception) {
            AudioCaptureHub.setError("Không khởi tạo được bộ đọc màn hình: ${e.localizedMessage}")
            stopCapture()
            return
        }

        val display = try {
            projection.createVirtualDisplay(
                "SubTapScreenBilingual",
                capW,
                capH,
                capDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler
            )
        } catch (e: Exception) {
            runCatching { reader.close() }
            AudioCaptureHub.setError("Không tạo được màn hình ảo quét chữ: ${e.localizedMessage}")
            stopCapture()
            return
        }

        imageReader = reader
        virtualDisplay = display
        isZaloPaused = false
        zaloOverlayController.setPaused(false)
        zaloOverlayController.renderItems(emptyList())
        zaloOverlayController.show()
        AudioCaptureHub.setOverlayVisible(true)

        val startTimeMs = System.currentTimeMillis()
        var lastSignature = ""
        var seenConfigVersion = TranslationConfigHub.configVersion.value

        zaloScanJob?.cancel()
        zaloScanJob = serviceScope.launch {
            while (isActive && isCapturing && sessionCounter == mySession && activeMode == CaptureMode.ZALO_SCREEN) {
                delay(1150L)
                if (!isCapturing || sessionCounter != mySession) break
                if (isZaloPaused) continue

                val curConfigVersion = TranslationConfigHub.configVersion.value
                if (curConfigVersion != seenConfigVersion) {
                    seenConfigVersion = curConfigVersion
                    screenTransCache.clear()
                    lastSignature = ""
                }

                val elapsedSec = ((System.currentTimeMillis() - startTimeMs) / 1000L).toInt()
                val overlayScreenRect = zaloOverlayController.getOverlayBoundsOnScreen()

                val bitmap = withContext(Dispatchers.Default) {
                    grabLatestBitmap(reader, capW, capH)
                } ?: continue

                val extractedMessages = try {
                    withContext(Dispatchers.Default) {
                        extractMergedMessagesFromBitmap(
                            bitmap = bitmap,
                            capW = capW,
                            capH = capH,
                            screenW = screenW,
                            screenH = screenH,
                            overlayScreenRect = overlayScreenRect
                        )
                    }
                } catch (_: Exception) {
                    emptyList()
                } finally {
                    bitmap.recycle()
                }

                if (!isCapturing || sessionCounter != mySession) break

                val signature = extractedMessages.joinToString("||")
                if (signature == lastSignature) {
                    AudioCaptureHub.updateZaloScanStatus(extractedMessages.size, elapsedSec)
                    continue
                }

                if (extractedMessages.isEmpty()) {
                    lastSignature = ""
                    AudioCaptureHub.updateZaloScanStatus(0, elapsedSec)
                    continue
                }

                if (translator.modelStatus.value !is ModelStatus.Ready) {
                    translator.ensureModelDownloaded()
                }

                val translatedItems = buildList {
                    for (message in extractedMessages) {
                        val isVi = isVietnameseMessage(message)
                        val cacheKey = "${if (isVi) "VI" else "EN"}:$message"
                        val cached = screenTransCache[cacheKey]
                        val result = if (cached != null) {
                            cached
                        } else {
                            val (translatedText, usedAi) = translator.translateSmart(message, isViToEn = isVi)
                            if (translatedText.isNotBlank()) {
                                val entry = CachedTranslation(translatedText, usedAi)
                                putBoundedCache(screenTransCache, cacheKey, entry)
                                entry
                            } else {
                                null
                            }
                        }
                        if (result != null && result.text.isNotBlank()) {
                            add(
                                BilingualChatItem(
                                    id = cacheKey,
                                    original = message,
                                    translated = result.text,
                                    isViToEn = isVi,
                                    isAiSmooth = result.isAiSmooth
                                )
                            )
                        }
                    }
                }

                if (!isCapturing || sessionCounter != mySession) break
                lastSignature = signature
                zaloOverlayController.renderItems(translatedItems)
                AudioCaptureHub.updateZaloScanStatus(translatedItems.size, elapsedSec)
                updateNotification(
                    "Đang dịch ${translatedItems.size} tin nhắn/bình luận (${elapsedSec}s)",
                    CaptureMode.ZALO_SCREEN
                )
            }
        }
    }

    private fun grabLatestBitmap(reader: ImageReader, width: Int, height: Int): Bitmap? {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val rawBmp = Bitmap.createBitmap(
                width + rowPadding / pixelStride,
                height,
                Bitmap.Config.ARGB_8888
            )
            rawBmp.copyPixelsFromBuffer(buffer)
            if (rowPadding > 0) {
                val cropped = Bitmap.createBitmap(rawBmp, 0, 0, width, height)
                rawBmp.recycle()
                cropped
            } else {
                rawBmp
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * Quét từng dòng OCR -> lọc bỏ rác thời gian/nút bấm/tên tác giả -> gộp các dòng cùng bong bóng tin nhắn
     * hoặc cùng đoạn bình luận thành câu đầy đủ rồi mới dịch.
     */
    private suspend fun extractMergedMessagesFromBitmap(
        bitmap: Bitmap,
        capW: Int,
        capH: Int,
        screenW: Int,
        screenH: Int,
        overlayScreenRect: Rect?
    ): List<String> {
        val ocrResult = textRecognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitOcrText()
        val scaleX = if (screenW > 0) capW.toFloat() / screenW else 1f
        val scaleY = if (screenH > 0) capH.toFloat() / screenH else 1f

        val scaledOverlay = overlayScreenRect?.let { r ->
            Rect(
                (r.left * scaleX).roundToInt() - 10,
                (r.top * scaleY).roundToInt() - 10,
                (r.right * scaleX).roundToInt() + 10,
                (r.bottom * scaleY).roundToInt() + 10
            )
        }

        val minY = (capH * 0.09f).roundToInt()
        val maxY = (capH * 0.90f).roundToInt()

        val validLines = mutableListOf<OcrLineBox>()
        for (block in ocrResult.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val centerY = box.centerY()
                if (centerY < minY || centerY > maxY) continue
                if (scaledOverlay != null && Rect.intersects(box, scaledOverlay)) continue

                val cleaned = fixVietnameseOcrGlitches(line.text)
                if (isNoiseLine(cleaned)) continue
                validLines.add(OcrLineBox(cleaned, box))
            }
        }

        if (validLines.isEmpty()) return emptyList()

        // Sắp xếp từ trên xuống dưới, từ trái sang phải
        validLines.sortWith(compareBy<OcrLineBox> { it.box.top }.thenBy { it.box.left })

        // Gộp các dòng thuộc cùng một tin nhắn / bình luận
        val mergedGroups = mutableListOf<MutableList<OcrLineBox>>()
        for (line in validLines) {
            val prevGroup = mergedGroups.lastOrNull()
            if (prevGroup != null && shouldMergeIntoSameMessage(prevGroup, line, capW)) {
                prevGroup.add(line)
            } else {
                mergedGroups.add(mutableListOf(line))
            }
        }

        return mergedGroups
            .map { group ->
                fixVietnameseOcrGlitches(group.joinToString(" ") { it.text })
            }
            .filter { msg -> !isNoiseFinalMessage(msg) }
            .distinct()
            .takeLast(7)
    }

    private fun shouldMergeIntoSameMessage(
        group: List<OcrLineBox>,
        next: OcrLineBox,
        capW: Int
    ): Boolean {
        val prev = group.last()
        val first = group.first()
        val avgH = maxOf(prev.box.height(), next.box.height()).coerceAtLeast(14)

        val vGap = next.box.top - prev.box.bottom
        // Dòng xuống hàng trong cùng 1 tin nhắn/bình luận có khoảng cách nhỏ hơn ~0.9x chiều cao chữ;
        // giữa 2 bong bóng chat riêng hoặc 2 bình luận khác nhau thường lớn hơn >1.2x.
        if (vGap < -(avgH / 2) || vGap > (avgH * 0.92f).roundToInt()) {
            return false
        }

        val alignTol = maxOf((capW * 0.06f).roundToInt(), avgH * 2)
        val sameLeft = abs(next.box.left - first.box.left) <= alignTol ||
            abs(next.box.left - prev.box.left) <= alignTol
        val sameRight = abs(next.box.right - first.box.right) <= alignTol ||
            abs(next.box.right - prev.box.right) <= alignTol

        // Kiểm tra thêm độ chồng ngang để không gộp nhầm 2 cột hoàn toàn khác nhau
        val overlapW = min(prev.box.right, next.box.right) - maxOf(prev.box.left, next.box.left)
        val minW = min(prev.box.width(), next.box.width()).coerceAtLeast(1)
        val hasOverlap = overlapW >= (minW * 0.35f).roundToInt()

        return (sameLeft || sameRight) && hasOverlap
    }

    /** Khử các lỗi đặc trưng của ML Kit OCR trên chữ Việt (như đúp dấu: vâất -> vất, đưược -> được). */
    private fun fixVietnameseOcrGlitches(raw: String): String {
        var s = raw.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        for ((regex, repl) in VI_OCR_DOUBLE_VOWEL_FIXES) {
            s = regex.replace(s, repl)
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun isNoiseLine(text: String): Boolean {
        if (text.length < 2) return true
        if (!text.any { it.isLetter() }) return true

        val lower = text.lowercase()
        // 1. Mốc thời gian / ngày tháng (10:20 Hôm nay, 09:17, Hôm qua 14:30, 29/12/2026...)
        if (TIME_BANNER_REGEX.matches(text)) return true
        if (DATE_BANNER_REGEX.matches(text)) return true
        if (CONTAINS_TIME_WITH_DAY_REGEX.matches(lower)) return true

        // 2. Dòng tên tác giả + thời gian bình luận Facebook / TikTok (Steve Lee · 7 giờ, Dipto Hossen · 53 phút...)
        if (AUTHOR_RELATIVE_TIME_REGEX.matches(text)) return true
        if (PURE_RELATIVE_TIME_REGEX.matches(lower)) return true

        // 3. Các nút giao diện (Trả lời / Trả lài, Thích, Chia sẻ, Bình luận dưới tên...)
        if (REPLY_OR_ACTION_REGEX.matches(lower)) return true
        if (lower in UI_NOISE_EXACT) return true
        if (UI_NOISE_PREFIXES.any { lower.startsWith(it) }) return true
        if (STATS_LINE_REGEX.matches(lower)) return true

        return false
    }

    private fun isNoiseFinalMessage(msg: String): Boolean {
        if (msg.length < 3) return true
        if (isNoiseLine(msg)) return true
        val words = msg.split(Regex("\\s+")).filter { it.any { ch -> ch.isLetter() } }
        if (words.isEmpty()) return true
        // Bỏ qua các thẻ @tag tên riêng thuần túy trên Facebook (2-3 từ viết hoa đầu mỗi từ, không dấu Việt, không chứa động từ/từ nối)
        if (!VIETNAMESE_DIACRITIC_REGEX.containsMatchIn(msg) && words.size in 2..3) {
            val allCapitalized = words.all { it.firstOrNull()?.isUpperCase() == true }
            val hasCommonEn = words.any { it.lowercase() in COMMON_ENGLISH_WORDS }
            val hasCommonVi = words.any { it.lowercase() in UNACCENTED_VI_WORDS }
            if (allCapitalized && !hasCommonEn && !hasCommonVi) {
                return true
            }
        }
        return false
    }

    /**
     * Phân loại chuẩn chiều dịch:
     * - Có dấu tiếng Việt -> Tiếng Việt (Việt -> Anh).
     * - Không dấu nhưng có từ >= 2 từ thuần Việt không dấu (và nhiều hơn từ tiếng Anh) -> Tiếng Việt (Việt -> Anh).
     * - Còn lại -> Tiếng Anh (Anh -> Việt).
     */
    private fun isVietnameseMessage(text: String): Boolean {
        if (VIETNAMESE_DIACRITIC_REGEX.containsMatchIn(text)) return true
        val words = text.lowercase()
            .split(Regex("[^a-z']+"))
            .filter { it.length >= 2 }
        if (words.isEmpty()) return false
        val viHits = words.count { it in UNACCENTED_VI_WORDS }
        val enHits = words.count { it in COMMON_ENGLISH_WORDS }
        return viHits >= 2 && viHits > enHits
    }

    private fun putBoundedCache(
        map: LinkedHashMap<String, CachedTranslation>,
        key: String,
        value: CachedTranslation
    ) {
        if (map.size >= 160) {
            val firstKey = map.entries.firstOrNull()?.key
            if (firstKey != null) map.remove(firstKey)
        }
        map[key] = value
    }

    // ==================== CHẾ ĐỘ 2: LIVE SUB (NGHE DỊCH LIVESTREAM) ====================

    private fun startLiveSubPipeline(
        projection: MediaProjection,
        mySession: Long,
        showOverlay: Boolean
    ) {
        sttQueue.clear()
        liveController.reset()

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
                        updateNotification(noteText, CaptureMode.LIVE_SUB)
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
        zaloScanJob?.cancel()
        zaloScanJob = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null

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

        if (::overlayController.isInitialized) overlayController.hide()
        if (::zaloOverlayController.isInitialized) zaloOverlayController.hide()
        AudioCaptureHub.setOverlayVisible(false)

        if (customMessage != null) {
            AudioCaptureHub.setError(customMessage)
        } else if (wasCapturing) {
            AudioCaptureHub.markStopped()
        }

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
        if (::overlayController.isInitialized) overlayController.hide()
        if (::zaloOverlayController.isInitialized) zaloOverlayController.hide()
        serviceScope.cancel()
        runCatching { textRecognizer.close() }
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        isTtsReady = false
        if (::translator.isInitialized) translator.close()
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Thu âm & phụ đề nổi SubTap",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Hiển thị trạng thái khi SubTap đang dịch Live hoặc dịch màn hình 2 chiều"
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, mode: CaptureMode): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleOverlayPending = PendingIntent.getService(
            this,
            2,
            Intent(this, AudioCaptureService::class.java).apply { action = ACTION_TOGGLE_OVERLAY },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (mode == CaptureMode.ZALO_SCREEN) "SubTap Song Ngữ 2 Chiều" else "SubTap Live"
        val toggleLabel = if (mode == CaptureMode.ZALO_SCREEN) "Ẩn/Hiện bảng" else "Ẩn/Hiện sub"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_view, toggleLabel, toggleOverlayPending)
            .addAction(android.R.drawable.ic_media_pause, "Dừng", stopPending)
            .build()
    }

    private fun updateNotification(text: String, mode: CaptureMode) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text, mode))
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
        private const val EXTRA_MODE = "extra_mode"
        private const val EXTRA_PAUSED = "extra_paused"

        private val VI_OCR_DOUBLE_VOWEL_FIXES: List<Pair<Regex, String>> = listOf(
            Regex("[âÂ]([ấầẩẫậẤẦẨẪẬ])") to "$1",
            Regex("([ấầẩẫậẤẦẨẪẬ])[âÂ]") to "$1",
            Regex("[ăĂ]([ắằẳẵặẮẰẲẴẶ])") to "$1",
            Regex("([ắằẳẵặẮẰẲẴẶ])[ăĂ]") to "$1",
            Regex("[êÊ]([ếềểễệẾỀỂỄỆ])") to "$1",
            Regex("([ếềểễệẾỀỂỄỆ])[êÊ]") to "$1",
            Regex("[ôÔ]([ốồổỗộỐỒỔỖỘ])") to "$1",
            Regex("([ốồổỗộỐỒỔỖỘ])[ôÔ]") to "$1",
            Regex("[ơƠ]([ớờởỡợỚỜỞỠỢ])") to "$1",
            Regex("([ớờởỡợỚỜỞỠỢ])[ơƠ]") to "$1",
            Regex("[ưƯ]([ứừửữựỨỪỬỮỰ])") to "$1",
            Regex("([ứừửữựỨỪỬỮỰ])[ưƯ]") to "$1",
            Regex("[aA]([áàảãạÁÀẢÃẠ])") to "$1",
            Regex("[eE]([éèẻẽẹÉÈẺẼẸ])") to "$1",
            Regex("[oO]([óòỏõọÓÒỎÕỌ])") to "$1",
            Regex("[uU]([úùủũụÚÙỦŨỤ])") to "$1",
            Regex("[iI]([íìỉĩịÍÌỈĨỊ])") to "$1"
        )

        private val TIME_BANNER_REGEX = Regex(
            "^\\d{1,2}[:.]\\d{2}(\\s*(am|pm|ch|sa))?(\\s*(,|\\-|•|·)?\\s*(hôm nay|hom nay|hôm qua|hom qua|today|yesterday|thứ\\s*\\d|thu\\s*\\d|chủ nhật|cn|\\d{1,2}/\\d{1,2}(/\\d{2,4})?))?$",
            RegexOption.IGNORE_CASE
        )

        private val DATE_BANNER_REGEX = Regex(
            "^(hôm nay|hom nay|hôm qua|hom qua|today|yesterday|thứ\\s*\\d|thu\\s*\\d|chủ nhật)\\s*(,|\\-|•|·)?\\s*(\\d{1,2}[:.]\\d{2}(\\s*(am|pm|ch|sa))?|\\d{1,2}/\\d{1,2}(/\\d{2,4})?)?$",
            RegexOption.IGNORE_CASE
        )

        private val CONTAINS_TIME_WITH_DAY_REGEX = Regex(
            "^(\\d{1,2}[:.]\\d{2}\\s+.*(hôm nay|hom nay|hôm qua|hom qua|today|yesterday|thứ|ngày|ngay)|.*(hôm nay|hom nay|hôm qua|hom qua)\\s+\\d{1,2}[:.]\\d{2})$"
        )

        private val AUTHOR_RELATIVE_TIME_REGEX = Regex(
            "^.+([·•・\\-]|\\s)\\s*\\d+\\s*(giờ|gio|phút|phut|giây|giay|ngày|ngay|tuần|tuan|tháng|thang|năm|nam|h|m|d|w|yr|s)\\s*$",
            RegexOption.IGNORE_CASE
        )

        private val PURE_RELATIVE_TIME_REGEX = Regex(
            "^(\\d+\\s*(giờ|gio|phút|phut|giây|giay|ngày|ngay|tuần|tuan|tháng|thang|năm|nam|h|m|d|w)\\s*(trước|truoc|ago)?|vừa xong|vua xong|just now)$"
        )

        private val REPLY_OR_ACTION_REGEX = Regex(
            "^(trả|tra)\\s+(lời|lài|loi|lai|lơi)(\\s+\\d+)?$|^(thích|thich|like|reply|share|chia sẻ|chia se|xem thêm|xem them|ẩn|an)(\\s+\\d+)?$"
        )

        private val STATS_LINE_REGEX = Regex(
            "^\\d+[.,]?\\d*[km]?\\s*(lượt thích|luot thich|lượt chia sẻ|luot chia se|bình luận|binh luan|câu trả lời|cau tra loi|likes|comments|shares|replies)$"
        )

        private val UI_NOISE_EXACT = setOf(
            "hôm nay", "hom nay", "hôm qua", "hom qua", "tin nhắn", "tin nhan",
            "đã xem", "da xem", "đã gửi", "da gui", "đã nhận", "da nhan",
            "nhập tin nhắn", "nhap tin nhan", "gửi", "gui", "bình luận", "binh luan",
            "tác giả", "tac gia", "chủ phòng", "chu phong", "trang chủ", "cửa hàng",
            "hộp thư", "hồ sơ", "đang live", "nhấn để xem live"
        )

        private val UI_NOISE_PREFIXES = listOf(
            "đã xem", "da xem", "đã nhận", "da nhan", "hoạt động", "hoat dong",
            "truy cập", "truy cap", "nhập tin nhắn", "nhap tin nhan",
            "bình luận dưới tên", "binh luan duoi ten", "viết bình luận", "viet binh luan",
            "xem tất cả", "xem tat ca", "xem thêm", "xem them", "đăng lại cho",
            "subtap", "song ngữ", "zalo song"
        )

        private val VIETNAMESE_DIACRITIC_REGEX = Regex(
            "[ăâđêôơưàáảãạằắẳẵặầấẩẫậèéẻẽẹềếểễệìíỉĩịòóỏõọồốổỗộờớởỡợùúủũụừứửữựỳýỷỹỵ" +
                "ĂÂĐÊÔƠƯÀÁẢÃẠẰẮẲẴẶẦẤẨẪẬÈÉẺẼẸỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌỒỐỔỖỘỜỚỞỠỢÙÚỦŨỤỪỨỬỮỰỲÝỶỸỴ]"
        )

        private val UNACCENTED_VI_WORDS = setOf(
            "khong", "duoc", "nguoi", "nhung", "chao", "truoc", "giup", "chuyen",
            "muon", "biet", "nhieu", "thuong", "ngay", "chua", "khac", "phai",
            "thich", "binh", "luan", "nhan", "dang", "viet", "cung", "vay",
            "roi", "nhe", "nha", "cam", "moi", "nhanh", "qua", "the", "anh",
            "em", "chi", "minh", "ban", "cho", "cua", "voi", "nay", "cai",
            "lam", "luon", "thoi", "sao", "dau", "quyen", "lich", "xem", "gui"
        )

        private val COMMON_ENGLISH_WORDS = setOf(
            "the", "and", "you", "that", "for", "with", "this", "have", "from",
            "they", "would", "there", "their", "what", "about", "which", "when",
            "make", "like", "just", "know", "take", "into", "your", "good",
            "some", "could", "them", "other", "than", "then", "look", "only",
            "come", "over", "think", "also", "back", "after", "work", "well",
            "even", "want", "because", "these", "give", "most", "really", "very",
            "hello", "thanks", "thank", "please", "sorry", "today", "tomorrow",
            "are", "was", "were", "been", "not", "but", "can", "will", "how",
            "why", "where", "if", "its", "it's", "video", "close", "play", "to",
            "of", "in", "on", "is", "be", "we", "he", "she", "it", "my", "our"
        )

        fun startLiveSub(context: Context, resultCode: Int, data: Intent, showOverlay: Boolean) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_SHOW_OVERLAY, showOverlay)
                putExtra(EXTRA_MODE, CaptureMode.LIVE_SUB.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startZaloScreen(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_SHOW_OVERLAY, true)
                putExtra(EXTRA_MODE, CaptureMode.ZALO_SCREEN.name)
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
