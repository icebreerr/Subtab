package com.yourname.subtap.flashcard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yourname.subtap.MainActivity
import com.yourname.subtap.data.SavedVocabItem
import com.yourname.subtap.data.VocabRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Dịch vụ hiển thị Flashcard từ vựng ngẫu nhiên trên màn hình khóa & thanh thông báo:
 * - Tự đổi từ sau mỗi N phút (mặc định 3 phút, tùy chỉnh trong app).
 * - Tự kiểm tra và đổi ngay khi bật sáng màn hình khóa nếu đã đủ thời gian.
 * - Tắt âm thanh/rung để không làm phiền, vẫn giữ quyền hiển thị công khai trên màn hình khóa.
 */
class FlashcardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timerJob: Job? = null
    private var isRunning = false

    private var currentCard: SavedVocabItem? = null
    private var nextSwapRealtimeMs: Long = 0L

    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    private val screenWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isRunning) return
            if (SystemClock.elapsedRealtime() >= nextSwapRealtimeMs) {
                showNextRandomCard()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        VocabRepository.init(applicationContext)
        createNotificationChannel()

        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.US)
                isTtsReady = res != TextToSpeech.LANG_MISSING_DATA &&
                    res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            screenWakeReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopFlashcardService()
                return START_NOT_STICKY
            }
            ACTION_NEXT -> {
                if (isRunning) {
                    showNextRandomCard()
                }
                return START_STICKY
            }
            ACTION_SPEAK -> {
                val word = currentCard?.word ?: ""
                if (isTtsReady && word.isNotBlank()) {
                    tts?.speak(word, TextToSpeech.QUEUE_FLUSH, null, "subtap_flashcard_tts")
                }
                return START_STICKY
            }
            ACTION_REFRESH_INTERVAL -> {
                if (isRunning) {
                    scheduleNextSwapFromNow()
                    pushNotification(currentCard)
                }
                return START_STICKY
            }
            else -> {
                startFlashcardLoop()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        timerJob?.cancel()
        VocabRepository.setFlashcardRunning(false)
        runCatching { unregisterReceiver(screenWakeReceiver) }
        scope.cancel()
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        super.onDestroy()
    }

    private fun startFlashcardLoop() {
        isRunning = true
        VocabRepository.setFlashcardRunning(true)

        val firstCard = VocabRepository.pickRandomNext(excludeId = currentCard?.id)
        currentCard = firstCard
        VocabRepository.setCurrentFlashcard(firstCard)
        scheduleNextSwapFromNow()

        val notification = buildNotification(firstCard)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive && isRunning) {
                val remainingMs = nextSwapRealtimeMs - SystemClock.elapsedRealtime()
                if (remainingMs <= 0L) {
                    showNextRandomCard()
                } else {
                    delay(minOf(remainingMs, 15_000L))
                }
            }
        }
    }

    private fun showNextRandomCard() {
        val next = VocabRepository.pickRandomNext(excludeId = currentCard?.id)
        currentCard = next
        VocabRepository.setCurrentFlashcard(next)
        scheduleNextSwapFromNow()
        pushNotification(next)
    }

    private fun scheduleNextSwapFromNow() {
        val minutes = VocabRepository.intervalMinutes.value.coerceIn(1, 240)
        nextSwapRealtimeMs = SystemClock.elapsedRealtime() + minutes * 60_000L
    }

    private fun stopFlashcardService() {
        isRunning = false
        timerJob?.cancel()
        VocabRepository.setFlashcardRunning(false)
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
            "Flashcard từ vựng màn hình khóa",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Hiển thị từ vựng ngẫu nhiên định kỳ ngay trên màn hình khóa"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(card: SavedVocabItem?): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            20,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val nextPending = PendingIntent.getService(
            this,
            21,
            Intent(this, FlashcardService::class.java).apply { action = ACTION_NEXT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val speakPending = PendingIntent.getService(
            this,
            22,
            Intent(this, FlashcardService::class.java).apply { action = ACTION_SPEAK },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPending = PendingIntent.getService(
            this,
            23,
            Intent(this, FlashcardService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val intervalMin = VocabRepository.intervalMinutes.value
        val totalWords = VocabRepository.items.value.size

        val title = if (card != null) {
            if (card.ipa.isNotBlank()) "${card.word}${card.ipa}" else card.word
        } else {
            "Sổ từ vựng SubTap đang trống"
        }

        val shortText = if (card != null) {
            if (card.partOfSpeech.isNotBlank()) "(${card.partOfSpeech})${card.meaning}" else card.meaning
        } else {
            "Hãy chạm lưu vài từ tiếng Anh trong SubTap để ôn tập trên màn hình khóa."
        }

        val bigText = if (card != null) {
            buildString {
                if (card.partOfSpeech.isNotBlank()) append("(${card.partOfSpeech}) ")
                append(card.meaning)
                if (card.exampleSentence.isNotBlank()) {
                    append("\nVD: \"${card.exampleSentence}\"")
                }
                append("\nĐổi từ mỗi $intervalMin phút • Sổ: $totalWords từ")
            }
        } else {
            shortText
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(title)
            .setContentText(shortText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_media_next, "Từ tiếp", nextPending)
            .addAction(android.R.drawable.ic_lock_silent_mode_off, "Đọc", speakPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Tắt", stopPending)
            .build()
    }

    private fun pushNotification(card: SavedVocabItem?) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(card))
    }

    companion object {
        private const val CHANNEL_ID = "subtap_flashcard_lockscreen"
        private const val NOTIFICATION_ID = 1002
        private const val ACTION_START = "com.yourname.subtap.flashcard.START"
        private const val ACTION_STOP = "com.yourname.subtap.flashcard.STOP"
        private const val ACTION_NEXT = "com.yourname.subtap.flashcard.NEXT"
        private const val ACTION_SPEAK = "com.yourname.subtap.flashcard.SPEAK"
        private const val ACTION_REFRESH_INTERVAL = "com.yourname.subtap.flashcard.REFRESH"

        fun start(context: Context) {
            val intent = Intent(context, FlashcardService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, FlashcardService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun nextWord(context: Context) {
            val intent = Intent(context, FlashcardService::class.java).apply {
                action = ACTION_NEXT
            }
            runCatching { context.startService(intent) }
        }

        fun refreshInterval(context: Context) {
            val intent = Intent(context, FlashcardService::class.java).apply {
                action = ACTION_REFRESH_INTERVAL
            }
            runCatching { context.startService(intent) }
        }
    }
}
