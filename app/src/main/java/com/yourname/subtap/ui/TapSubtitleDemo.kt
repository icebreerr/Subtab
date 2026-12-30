package com.yourname.subtap.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.yourname.subtap.data.SavedVocabItem
import com.yourname.subtap.data.SharedWordDictionary
import com.yourname.subtap.data.VocabRepository
import com.yourname.subtap.data.WordEntry
import com.yourname.subtap.engine.AudioCaptureHub
import com.yourname.subtap.engine.AudioCaptureService
import com.yourname.subtap.engine.AudioCaptureState
import com.yourname.subtap.engine.CaptureMode
import com.yourname.subtap.engine.LiveSubtitleController
import com.yourname.subtap.engine.ModelStatus
import com.yourname.subtap.engine.OfflineEnViTranslator
import com.yourname.subtap.engine.TranscriptHistoryItem
import com.yourname.subtap.engine.TranslationConfigHub
import com.yourname.subtap.engine.VoskModelManager
import com.yourname.subtap.engine.VoskModelState
import com.yourname.subtap.flashcard.FlashcardService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private data class StyledWordToken(
    val token: com.yourname.subtap.data.WordToken,
    val isLiveTail: Boolean
)

private enum class DisplayMode {
    STATIC,
    SIMULATION,
    REAL_LIVE
}

private val demoLiveSentences = listOf(
    "Welcome back to the livestream, everyone! I really appreciate you joining tonight.",
    "If you can't understand a fast speaker, just tap any word right on the screen.",
    "Actually, my headphones are working smoothly even with loud background music.",
    "Leave a comment below if you want to practice English pronunciation together!"
)

private class WordPopupPositionProvider(
    private val gapPx: Int,
    private val screenMarginPx: Int
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val centeredX = anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2
        val maxX = (windowSize.width - popupContentSize.width - screenMarginPx)
            .coerceAtLeast(screenMarginPx)
        val x = centeredX.coerceIn(screenMarginPx, maxX)

        val aboveY = anchorBounds.top - popupContentSize.height - gapPx
        val y = if (aboveY >= screenMarginPx) aboveY else anchorBounds.bottom + gapPx
        return IntOffset(x, y)
    }
}

@Composable
fun TapSubtitleDemoScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val translator = remember { OfflineEnViTranslator() }
    val modelStatus by translator.modelStatus.collectAsState()
    val voskState by VoskModelManager.state.collectAsState()
    val captureState by AudioCaptureHub.state.collectAsState()
    val serviceLiveState by AudioCaptureHub.liveSubtitle.collectAsState()
    val historyItems by AudioCaptureHub.history.collectAsState()

    val savedVocab by VocabRepository.items.collectAsState()
    val flashcardInterval by VocabRepository.intervalMinutes.collectAsState()
    val isFlashcardRunning by VocabRepository.isFlashcardRunning.collectAsState()
    val currentFlashcard by VocabRepository.currentFlashcard.collectAsState()

    val useAiSmooth by TranslationConfigHub.useAiSmooth.collectAsState()
    val savedApiKey by TranslationConfigHub.apiKey.collectAsState()
    val showPrevViTranslation by TranslationConfigHub.showPrevViTranslation.collectAsState()
    val lastAiError by TranslationConfigHub.lastAiError.collectAsState()

    val simController = remember(scope, translator) {
        LiveSubtitleController(
            scope = scope,
            translateEnToVi = { text -> translator.translate(text) }
        )
    }
    val simLiveState by simController.uiState.collectAsState()

    val wordTranslationCache = remember { mutableStateMapOf<String, String>() }

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var autoOpenOverlay by remember { mutableStateOf(true) }
    var pendingCaptureMode by remember { mutableStateOf(CaptureMode.LIVE_SUB) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var displayMode by remember { mutableStateOf(DisplayMode.STATIC) }
    var isSimPlaying by remember { mutableStateOf(false) }
    var simSentenceIndex by remember { mutableIntStateOf(0) }
    var simWordIndex by remember { mutableIntStateOf(1) }
    var simulationRunId by remember { mutableIntStateOf(0) }

    val openOverlaySettings: () -> Unit = {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        runCatching { context.startActivity(intent) }
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            FlashcardService.start(context)
        }
    }

    val toggleFlashcardService: (Boolean) -> Unit = { enable ->
        if (enable) {
            val needNotifyPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            if (needNotifyPerm) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                FlashcardService.start(context)
            }
        } else {
            FlashcardService.stop(context)
        }
    }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch { VoskModelManager.importFromUri(context, uri) }
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            if (pendingCaptureMode == CaptureMode.ZALO_SCREEN) {
                AudioCaptureService.startZaloScreen(context, result.resultCode, data)
            } else {
                val shouldShowOverlay = autoOpenOverlay && Settings.canDrawOverlays(context)
                AudioCaptureService.startLiveSub(context, result.resultCode, data, shouldShowOverlay)
            }
        } else {
            AudioCaptureHub.setMessage("Bạn đã hủy cấp quyền chia sẻ màn hình.")
        }
    }

    val startProjectionPrompt: () -> Unit = {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(
                MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(intent)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (pendingCaptureMode == CaptureMode.ZALO_SCREEN) {
            startProjectionPrompt()
        } else {
            val audioGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
            if (audioGranted) {
                startProjectionPrompt()
            } else {
                AudioCaptureHub.setError("Cần quyền Ghi âm (micro) để Android cho phép thu âm nội bộ.")
            }
        }
    }

    val onStartLiveSubClick: () -> Unit = {
        pendingCaptureMode = CaptureMode.LIVE_SUB
        val neededPermissions = buildList {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (neededPermissions.isEmpty()) {
            startProjectionPrompt()
        } else {
            permissionLauncher.launch(neededPermissions.toTypedArray())
        }
    }

    val onStartScreenTranslateClick: () -> Unit = {
        if (!Settings.canDrawOverlays(context)) {
            openOverlaySettings()
        } else {
            pendingCaptureMode = CaptureMode.ZALO_SCREEN
            val neededPermissions = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (neededPermissions.isEmpty()) {
                startProjectionPrompt()
            } else {
                permissionLauncher.launch(neededPermissions.toTypedArray())
            }
        }
    }

    var isTtsReady by remember { mutableStateOf(false) }
    val ttsRef = remember { mutableStateOf<TextToSpeech?>(null) }

    DisposableEffect(context) {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = engine?.setLanguage(Locale.US)
                isTtsReady = res != TextToSpeech.LANG_MISSING_DATA &&
                    res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
        ttsRef.value = engine
        onDispose {
            engine?.stop()
            engine?.shutdown()
            ttsRef.value = null
            isTtsReady = false
        }
    }

    DisposableEffect(translator) {
        onDispose { translator.close() }
    }

    LaunchedEffect(context) {
        VocabRepository.init(context)
        TranslationConfigHub.init(context)
        VoskModelManager.refreshStatus(context)
    }

    LaunchedEffect(translator) {
        translator.ensureModelDownloaded()
    }

    LaunchedEffect(captureState.isCapturing, captureState.activeMode) {
        if (captureState.isCapturing && captureState.activeMode == CaptureMode.LIVE_SUB) {
            isSimPlaying = false
            displayMode = DisplayMode.REAL_LIVE
        }
    }

    val staticEnglish = "I can't believe it's already working, really smoothly!"
    var staticVietnamese by remember { mutableStateOf("Tôi không thể tin là nó đã chạy mượt đến vậy!") }

    LaunchedEffect(modelStatus) {
        if (modelStatus is ModelStatus.Ready) {
            val mlTranslated = translator.translate(staticEnglish)
            if (mlTranslated.isNotBlank()) {
                staticVietnamese = mlTranslated
            }
        }
    }

    LaunchedEffect(displayMode, isSimPlaying, simulationRunId) {
        if (displayMode != DisplayMode.SIMULATION || !isSimPlaying) return@LaunchedEffect
        for (sIdx in simSentenceIndex until demoLiveSentences.size) {
            val sentence = demoLiveSentences[sIdx]
            val words = sentence.split(Regex("\\s+"))
            val startWord = if (sIdx == simSentenceIndex) simWordIndex else 1
            for (wIdx in startWord..words.size) {
                simSentenceIndex = sIdx
                simWordIndex = wIdx
                simController.onPartialSpeech(words.take(wIdx).joinToString(" "))
                delay(260L)
            }
            simController.onFinalSpeech(sentence)
            simSentenceIndex = sIdx + 1
            simWordIndex = 1
            delay(1200L)
        }
        isSimPlaying = false
    }

    val speakWord: (String) -> Unit = { word ->
        if (isTtsReady && word.isNotBlank()) {
            ttsRef.value?.speak(word, TextToSpeech.QUEUE_FLUSH, null, "subtap_word")
        }
    }

    val savedIds = remember(savedVocab) { savedVocab.map { it.id }.toSet() }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF10131A)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "SubTap v0.11",
                color = Color(0xFFFFE066),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(10.dp))

            ModelStatusBanner(
                status = modelStatus,
                onRetry = { scope.launch { translator.ensureModelDownloaded() } }
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Thẻ 1: Dịch Màn Hình Song Ngữ 2 Chiều (chuyển tự do giữa mọi app) + Dịch mượt AI
            ScreenBilingualCard(
                hasOverlayPermission = hasOverlayPermission,
                isRunning = captureState.isCapturing && captureState.activeMode == CaptureMode.ZALO_SCREEN,
                isOverlayVisible = captureState.isOverlayVisible,
                statusText = if (captureState.activeMode == CaptureMode.ZALO_SCREEN) {
                    captureState.statusMessage
                } else {
                    "Chạy xuyên suốt mọi app (Zalo, Facebook, TikTok...): tự lọc giờ/nút bấm, gộp đủ câu và dịch 2 chiều Việt ⇄ Anh."
                },
                useAiSmooth = useAiSmooth,
                savedApiKey = savedApiKey,
                lastAiError = lastAiError,
                onStart = onStartScreenTranslateClick,
                onStop = { AudioCaptureService.stop(context) },
                onToggleOverlay = { AudioCaptureService.toggleOverlay(context) },
                onGrantOverlay = openOverlaySettings,
                onToggleAiSmooth = { enabled ->
                    TranslationConfigHub.setUseAiSmooth(context, enabled)
                },
                onSaveApiKey = { key ->
                    TranslationConfigHub.setApiKey(context, key)
                    if (key.isNotBlank()) {
                        TranslationConfigHub.setUseAiSmooth(context, true)
                    }
                }
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Thẻ 2: Quản lý mô hình nhận diện giọng nói Vosk EN
            VoskModelCard(
                state = voskState,
                onDownload = { scope.launch { VoskModelManager.downloadAndInstall(context) } },
                onImportZip = {
                    zipPickerLauncher.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                            "*/*"
                        )
                    )
                },
                onDelete = { scope.launch { VoskModelManager.deleteModel(context) } }
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Thẻ 3: Quyền cửa sổ nổi (Overlay) & Cài đặt hiển thị phụ đề Live
            OverlayPermissionCard(
                hasPermission = hasOverlayPermission,
                autoOpenOverlay = autoOpenOverlay,
                showPrevViTranslation = showPrevViTranslation,
                isCapturing = captureState.isCapturing && captureState.activeMode == CaptureMode.LIVE_SUB,
                isOverlayVisible = captureState.isOverlayVisible,
                onAutoOpenChanged = { autoOpenOverlay = it },
                onShowPrevViChanged = { show ->
                    TranslationConfigHub.setShowPrevViTranslation(context, show)
                },
                onGrantClick = openOverlaySettings,
                onToggleOverlayNow = { AudioCaptureService.toggleOverlay(context) }
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Thẻ 4: Thu âm nội bộ + điều khiển phiên Live Sub
            AudioCaptureTestCard(
                state = captureState,
                isVoskReady = voskState is VoskModelState.Ready,
                willShowOverlay = autoOpenOverlay && hasOverlayPermission,
                onStart = onStartLiveSubClick,
                onStop = { AudioCaptureService.stop(context) }
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Thẻ 5: Sổ từ vựng & Flashcard màn hình khóa
            VocabAndFlashcardCard(
                savedVocab = savedVocab,
                intervalMinutes = flashcardInterval,
                isFlashcardRunning = isFlashcardRunning,
                currentFlashcard = currentFlashcard,
                isTtsReady = isTtsReady,
                isModelReady = modelStatus is ModelStatus.Ready,
                onToggleFlashcard = toggleFlashcardService,
                onUpdateInterval = { mins ->
                    VocabRepository.setIntervalMinutes(context, mins)
                    if (isFlashcardRunning) {
                        FlashcardService.refreshInterval(context)
                    }
                },
                onNextCardNow = { FlashcardService.nextWord(context) },
                onSeedStarter = { VocabRepository.seedStarterWords(context) },
                onAddManualWord = { word, meaning ->
                    scope.launch {
                        val key = VocabRepository.normalizeId(word)
                        val dict = SharedWordDictionary.lookupWord(key)
                        val resolvedMeaning = meaning.trim().ifBlank {
                            dict?.meaning ?: translator.translate(word.trim())
                        }
                        if (resolvedMeaning.isNotBlank()) {
                            VocabRepository.addOrUpdate(
                                context,
                                SavedVocabItem(
                                    id = key,
                                    word = dict?.word ?: word.trim(),
                                    ipa = dict?.ipa.orEmpty(),
                                    partOfSpeech = dict?.partOfSpeech.orEmpty(),
                                    meaning = resolvedMeaning
                                )
                            )
                        }
                    }
                },
                onSpeakWord = speakWord,
                onRemoveWord = { id -> VocabRepository.remove(context, id) }
            )

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = when (displayMode) {
                    DisplayMode.REAL_LIVE -> "Phụ đề trực tiếp từ âm thanh máy (chạm từ để tra & lưu)"
                    DisplayMode.SIMULATION -> "Chế độ giả lập Live: chạm từ bất kỳ để giữ câu & lưu từ"
                    DisplayMode.STATIC -> "Chạm vào bất kỳ từ tiếng Anh nào để dịch, nghe & lưu"
                },
                color = Color(0xFF9AA4B2),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(10.dp))

            val activeLiveState = if (displayMode == DisplayMode.REAL_LIVE) {
                serviceLiveState
            } else {
                simLiveState
            }

            if (displayMode != DisplayMode.STATIC && activeLiveState.previousLine != null) {
                val prev = activeLiveState.previousLine!!
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = prev.english,
                        color = Color(0xFF8C9AB0),
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                    if (showPrevViTranslation && prev.vietnamese.isNotBlank()) {
                        Text(
                            text = prev.vietnamese,
                            color = Color(0xFF606A7A),
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
            }

            if (displayMode == DisplayMode.STATIC) {
                InteractiveSubtitleBox(
                    utteranceId = 0L,
                    stableEnglish = staticEnglish,
                    liveTailEnglish = "",
                    vietnameseTranslation = staticVietnamese,
                    isVietnameseDraft = false,
                    isFrozen = false,
                    isTtsReady = isTtsReady,
                    modelStatus = modelStatus,
                    savedWordIds = savedIds,
                    wordTranslationCache = wordTranslationCache,
                    translateWord = { translator.translate(it) },
                    onSpeakWord = speakWord,
                    onToggleSaveWord = { item -> VocabRepository.toggleSave(context, item) },
                    onLookupStart = {},
                    onLookupEnd = {}
                )
            } else {
                val displayedVi = when {
                    activeLiveState.vietnameseDraft.isNotBlank() -> activeLiveState.vietnameseDraft
                    activeLiveState.fullEnglishText.isBlank() && displayMode == DisplayMode.REAL_LIVE -> {
                        if (captureState.isCapturing) {
                            if (voskState is VoskModelState.Ready) {
                                "Đang lắng nghe giọng nói tiếng Anh..."
                            } else {
                                "Hãy tải mô hình Vosk EN ở trên để hiện chữ tự động."
                            }
                        } else {
                            "Chưa có câu nào được ghi nhận trong phiên vừa rồi."
                        }
                    }
                    activeLiveState.fullEnglishText.isBlank() -> "Bấm \"Phát\" để chạy giả lập từng từ..."
                    modelStatus is ModelStatus.Downloading -> "Đang tải gói dịch Anh ⇄ Việt..."
                    modelStatus is ModelStatus.Ready -> "Đang dịch..."
                    else -> "Cần tải gói dịch Anh ⇄ Việt để dịch tự động."
                }
                InteractiveSubtitleBox(
                    utteranceId = activeLiveState.utteranceId,
                    stableEnglish = activeLiveState.stableEnglish,
                    liveTailEnglish = activeLiveState.liveTailEnglish,
                    vietnameseTranslation = displayedVi,
                    isVietnameseDraft = !activeLiveState.isTranslationFinal &&
                        activeLiveState.vietnameseDraft.isNotBlank(),
                    isFrozen = activeLiveState.isEffectivelyFrozen,
                    isTtsReady = isTtsReady,
                    modelStatus = modelStatus,
                    savedWordIds = savedIds,
                    wordTranslationCache = wordTranslationCache,
                    translateWord = { translator.translate(it) },
                    onSpeakWord = speakWord,
                    onToggleSaveWord = { item -> VocabRepository.toggleSave(context, item) },
                    onLookupStart = {
                        if (displayMode == DisplayMode.SIMULATION) {
                            simController.freezeForWordLookup()
                        } else {
                            AudioCaptureService.setManualPaused(context, true)
                        }
                    },
                    onLookupEnd = {
                        if (displayMode == DisplayMode.SIMULATION) {
                            simController.resumeLive()
                        } else {
                            AudioCaptureService.setManualPaused(context, false)
                        }
                    }
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (displayMode) {
                    DisplayMode.STATIC -> {
                        OutlinedButton(
                            onClick = {
                                displayMode = DisplayMode.SIMULATION
                                simSentenceIndex = 0
                                simWordIndex = 1
                                simController.reset()
                                simulationRunId++
                                isSimPlaying = true
                            }
                        ) {
                            Text("▶ Thử giả lập", color = Color.White)
                        }
                    }
                    DisplayMode.SIMULATION -> {
                        Button(
                            onClick = {
                                if (simSentenceIndex >= demoLiveSentences.size) {
                                    simSentenceIndex = 0
                                    simWordIndex = 1
                                    simController.reset()
                                    simulationRunId++
                                    isSimPlaying = true
                                } else {
                                    isSimPlaying = !isSimPlaying
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFFFE066),
                                contentColor = Color(0xFF10131A)
                            )
                        ) {
                            Text(
                                text = when {
                                    isSimPlaying -> "⏸ Tạm dừng"
                                    simSentenceIndex >= demoLiveSentences.size -> "↻ Phát lại"
                                    else -> "▶ Tiếp tục"
                                },
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                simSentenceIndex = 0
                                simWordIndex = 1
                                simController.reset()
                                simulationRunId++
                                isSimPlaying = true
                            }
                        ) {
                            Text("↻ Lại", color = Color.White)
                        }
                        TextButton(
                            onClick = {
                                isSimPlaying = false
                                simController.resumeLive()
                                displayMode = DisplayMode.STATIC
                            }
                        ) {
                            Text("Câu mẫu", color = Color(0xFF9AA4B2))
                        }
                    }
                    DisplayMode.REAL_LIVE -> {
                        if (!captureState.isCapturing) {
                            OutlinedButton(onClick = { displayMode = DisplayMode.STATIC }) {
                                Text("Về câu mẫu", color = Color.White)
                            }
                        }
                    }
                }
            }

            if (historyItems.isNotEmpty()) {
                Spacer(modifier = Modifier.height(22.dp))
                TranscriptHistoryCard(
                    items = historyItems,
                    onClear = { AudioCaptureHub.clearHistory() }
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun ScreenBilingualCard(
    hasOverlayPermission: Boolean,
    isRunning: Boolean,
    isOverlayVisible: Boolean,
    statusText: String,
    useAiSmooth: Boolean,
    savedApiKey: String,
    lastAiError: String?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onToggleOverlay: () -> Unit,
    onGrantOverlay: () -> Unit,
    onToggleAiSmooth: (Boolean) -> Unit,
    onSaveApiKey: (String) -> Unit
) {
    var showAiSettings by remember { mutableStateOf(false) }
    var keyDraft by remember(savedApiKey) { mutableStateOf(savedApiKey) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF181D27)),
        border = BorderStroke(1.dp, Color(0xFF33496B))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Dịch Màn Hình 2 Chiều (Mọi App)",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (isRunning) "● Đang chạy" else "Toàn màn hình",
                    color = if (isRunning) Color(0xFF7BE0A8) else Color(0xFF9EC5FE),
                    fontSize = 11.5.sp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = statusText,
                color = if (isRunning) Color(0xFF7BE0A8) else Color(0xFFAAB4C4),
                fontSize = 12.sp
            )

            Spacer(modifier = Modifier.height(10.dp))

            if (!hasOverlayPermission) {
                Button(
                    onClick = onGrantOverlay,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFFFE066),
                        contentColor = Color(0xFF10131A)
                    )
                ) {
                    Text("Cấp quyền Overlay trước", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            } else if (!isRunning) {
                Button(
                    onClick = onStart,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFFFE066),
                        contentColor = Color(0xFF10131A)
                    )
                ) {
                    Text("Bắt đầu dịch toàn màn hình (Việt ⇄ Anh)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onToggleOverlay) {
                        Text(
                            text = if (isOverlayVisible) "Ẩn bảng" else "Hiện bảng",
                            color = Color.White,
                            fontSize = 12.sp
                        )
                    }
                    OutlinedButton(
                        onClick = onStop,
                        border = BorderStroke(1.dp, Color(0xFFFF9B9B))
                    ) {
                        Text("⏹ Dừng dịch", color = Color(0xFFFF9B9B), fontSize = 12.sp)
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Color(0xFF283246))
            )
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "✨ Dịch mượt tự nhiên bằng AI",
                        color = Color(0xFFE4E9F2),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = when {
                            useAiSmooth && savedApiKey.isNotBlank() ->
                                lastAiError ?: "Đang bật • dịch khẩu ngữ Zalo/Facebook tự nhiên"
                            savedApiKey.isBlank() ->
                                "Tùy chọn: dán Gemini API Key miễn phí để dịch mềm mại hơn"
                            else -> "Đang dùng dịch Offline (ML Kit + lọc khẩu ngữ)"
                        },
                        color = when {
                            lastAiError != null -> Color(0xFFFFB499)
                            useAiSmooth && savedApiKey.isNotBlank() -> Color(0xFF7BE0A8)
                            else -> Color(0xFF8C97AA)
                        },
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = useAiSmooth && savedApiKey.isNotBlank(),
                    onCheckedChange = { wantEnable ->
                        if (wantEnable && savedApiKey.isBlank()) {
                            showAiSettings = true
                        } else {
                            onToggleAiSmooth(wantEnable)
                        }
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF10131A),
                        checkedTrackColor = Color(0xFF9EC5FE)
                    )
                )
            }

            TextButton(
                onClick = { showAiSettings = !showAiSettings },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (showAiSettings) "Ẩn cài đặt API Key" else if (savedApiKey.isBlank()) "Nhập Gemini API Key (miễn phí)" else "Đổi / xóa API Key",
                    color = Color(0xFF9EC5FE),
                    fontSize = 12.sp
                )
            }

            if (showAiSettings) {
                OutlinedTextField(
                    value = keyDraft,
                    onValueChange = { keyDraft = it },
                    label = { Text("Gemini API Key (aistudio.google.com/apikey)", fontSize = 11.sp) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF9EC5FE),
                        unfocusedBorderColor = Color(0xFF394154),
                        focusedLabelColor = Color(0xFF9EC5FE),
                        unfocusedLabelColor = Color(0xFF8C97AA),
                        cursorColor = Color(0xFF9EC5FE)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onSaveApiKey(keyDraft)
                            showAiSettings = false
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF9EC5FE),
                            contentColor = Color(0xFF10131A)
                        )
                    ) {
                        Text("Lưu & bật AI", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    }
                    if (savedApiKey.isNotBlank()) {
                        OutlinedButton(
                            onClick = {
                                keyDraft = ""
                                onSaveApiKey("")
                                onToggleAiSmooth(false)
                                showAiSettings = false
                            }
                        ) {
                            Text("Xóa Key", color = Color(0xFFFF9B9B), fontSize = 12.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Mẹo: chuyển qua bất kỳ app nào (Zalo, Facebook, TikTok, Chrome) đều tự dịch mà không phải quay lại SubTap. Bôi đen chữ → \"Dịch SubTap\" để dịch chuẩn 100% dấu.",
                color = Color(0xFF7D8798),
                fontSize = 11.sp
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VocabAndFlashcardCard(
    savedVocab: List<SavedVocabItem>,
    intervalMinutes: Int,
    isFlashcardRunning: Boolean,
    currentFlashcard: SavedVocabItem?,
    isTtsReady: Boolean,
    isModelReady: Boolean,
    onToggleFlashcard: (Boolean) -> Unit,
    onUpdateInterval: (Int) -> Unit,
    onNextCardNow: () -> Unit,
    onSeedStarter: () -> Unit,
    onAddManualWord: (word: String, meaning: String) -> Unit,
    onSpeakWord: (String) -> Unit,
    onRemoveWord: (String) -> Unit
) {
    var customMinuteInput by remember(intervalMinutes) { mutableStateOf(intervalMinutes.toString()) }
    var showAddForm by remember { mutableStateOf(false) }
    var showVocabList by remember { mutableStateOf(false) }
    var manualWord by remember { mutableStateOf("") }
    var manualMeaning by remember { mutableStateOf("") }

    val quickIntervals = listOf(1, 3, 5, 10, 15, 30)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF181D27)),
        border = BorderStroke(1.dp, Color(0xFF2D3548))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Sổ từ vựng & Flashcard khóa",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "${savedVocab.size} từ đã lưu",
                    color = if (savedVocab.isNotEmpty()) Color(0xFF7BE0A8) else Color(0xFFFFE066),
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Flashcard trên màn hình khóa",
                        color = Color(0xFFE4E9F2),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = if (isFlashcardRunning) {
                            "Đang hiện ngẫu nhiên • đổi mỗi $intervalMinutes phút"
                        } else {
                            "Tự đổi từ ngẫu nhiên mỗi $intervalMinutes phút ở thông báo"
                        },
                        color = if (isFlashcardRunning) Color(0xFF7BE0A8) else Color(0xFF8C97AA),
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = isFlashcardRunning,
                    onCheckedChange = onToggleFlashcard,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF10131A),
                        checkedTrackColor = Color(0xFF7BE0A8)
                    )
                )
            }

            if (isFlashcardRunning && currentFlashcard != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF222938))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Đang hiện: ${currentFlashcard.word}",
                            color = Color(0xFFFFE066),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = currentFlashcard.meaning,
                            color = Color(0xFFD5DCE6),
                            fontSize = 12.sp
                        )
                    }
                    TextButton(
                        onClick = onNextCardNow,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("Đổi từ", color = Color(0xFF9EC5FE), fontSize = 12.sp)
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = "Thời gian đổi từ ngẫu nhiên (phút):",
                color = Color(0xFFAAB4C4),
                fontSize = 12.sp
            )

            Spacer(modifier = Modifier.height(6.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                quickIntervals.forEach { mins ->
                    val active = intervalMinutes == mins
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) Color(0xFFFFE066) else Color(0xFF252D3D))
                            .clickable { onUpdateInterval(mins) }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "${mins}p",
                            color = if (active) Color(0xFF10131A) else Color(0xFFD5DCE6),
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = customMinuteInput,
                    onValueChange = { input ->
                        if (input.length <= 3 && input.all { it.isDigit() }) {
                            customMinuteInput = input
                        }
                    },
                    label = { Text("Tự nhập số phút (1–240)", fontSize = 11.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFFFFE066),
                        unfocusedBorderColor = Color(0xFF394154),
                        focusedLabelColor = Color(0xFFFFE066),
                        unfocusedLabelColor = Color(0xFF8C97AA),
                        cursorColor = Color(0xFFFFE066)
                    ),
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = {
                        val parsed = customMinuteInput.toIntOrNull()
                        if (parsed != null && parsed >= 1) {
                            onUpdateInterval(parsed)
                        }
                    }
                ) {
                    Text("Áp dụng", color = Color.White, fontSize = 12.sp)
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(onClick = { showVocabList = !showVocabList }) {
                    Text(
                        text = if (showVocabList) "Ẩn sổ từ" else "Xem sổ (${savedVocab.size})",
                        color = Color.White,
                        fontSize = 12.sp
                    )
                }
                OutlinedButton(onClick = { showAddForm = !showAddForm }) {
                    Text(
                        text = if (showAddForm) "Đóng" else "+ Thêm từ",
                        color = Color(0xFFFFE066),
                        fontSize = 12.sp
                    )
                }
                if (savedVocab.isEmpty()) {
                    TextButton(
                        onClick = onSeedStarter,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text("Nạp 6 từ mẫu", color = Color(0xFF9EC5FE), fontSize = 12.sp)
                    }
                }
            }

            if (showAddForm) {
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = manualWord,
                    onValueChange = { manualWord = it },
                    label = { Text("Từ tiếng Anh (vd: consistent)", fontSize = 12.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFFFFE066),
                        unfocusedBorderColor = Color(0xFF394154),
                        focusedLabelColor = Color(0xFFFFE066),
                        unfocusedLabelColor = Color(0xFF8C97AA),
                        cursorColor = Color(0xFFFFE066)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = manualMeaning,
                    onValueChange = { manualMeaning = it },
                    label = {
                        Text(
                            text = if (isModelReady) {
                                "Nghĩa tiếng Việt (để trống để tự dịch)"
                            } else {
                                "Nghĩa tiếng Việt"
                            },
                            fontSize = 12.sp
                        )
                    },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFFFFE066),
                        unfocusedBorderColor = Color(0xFF394154),
                        focusedLabelColor = Color(0xFFFFE066),
                        unfocusedLabelColor = Color(0xFF8C97AA),
                        cursorColor = Color(0xFFFFE066)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        if (manualWord.isNotBlank()) {
                            onAddManualWord(manualWord, manualMeaning)
                            manualWord = ""
                            manualMeaning = ""
                            showAddForm = false
                            showVocabList = true
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFFFE066),
                        contentColor = Color(0xFF10131A)
                    )
                ) {
                    Text("Lưu vào sổ từ vựng", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }

            if (showVocabList) {
                Spacer(modifier = Modifier.height(10.dp))
                if (savedVocab.isEmpty()) {
                    Text(
                        text = "Chưa có từ nào. Khi xem live hoặc bôi đen từ chọn \"Dịch SubTap\", bấm \"⭐ Lưu sổ từ\" để thêm.",
                        color = Color(0xFF8C97AA),
                        fontSize = 12.sp
                    )
                } else {
                    savedVocab.forEachIndexed { idx, item ->
                        if (idx > 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp)
                                    .height(1.dp)
                                    .background(Color(0xFF262E3F))
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = buildString {
                                        append(item.word)
                                        if (item.ipa.isNotBlank()) append("  ${item.ipa}")
                                    },
                                    color = Color(0xFFFFE066),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = if (item.partOfSpeech.isNotBlank()) {
                                        "(${item.partOfSpeech}) ${item.meaning}"
                                    } else {
                                        item.meaning
                                    },
                                    color = Color.White,
                                    fontSize = 13.sp
                                )
                                if (item.exampleSentence.isNotBlank()) {
                                    Text(
                                        text = "\"${item.exampleSentence}\"",
                                        color = Color(0xFF8C97AA),
                                        fontSize = 11.sp,
                                        fontStyle = FontStyle.Italic
                                    )
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = { onSpeakWord(item.word) },
                                    enabled = isTtsReady,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text("🔊", fontSize = 14.sp)
                                }
                                TextButton(
                                    onClick = { onRemoveWord(item.id) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text("✕", color = Color(0xFFFF9B9B), fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Mẹo Redmi/Xiaomi: để Flashcard hiện rõ ngoài màn hình khóa, vào Cài đặt → Ứng dụng → SubTap → Thông báo → bật \"Thông báo trên màn hình khóa\".",
                color = Color(0xFF7D8798),
                fontSize = 11.sp
            )
        }
    }
}

@Composable
private fun OverlayPermissionCard(
    hasPermission: Boolean,
    autoOpenOverlay: Boolean,
    showPrevViTranslation: Boolean,
    isCapturing: Boolean,
    isOverlayVisible: Boolean,
    onAutoOpenChanged: (Boolean) -> Unit,
    onShowPrevViChanged: (Boolean) -> Unit,
    onGrantClick: () -> Unit,
    onToggleOverlayNow: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF181D27)),
        border = BorderStroke(1.dp, Color(0xFF2D3548))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Cửa sổ nổi & Cài đặt Live",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (hasPermission) "● Đã cấp quyền" else "Chưa cấp quyền",
                    color = if (hasPermission) Color(0xFF7BE0A8) else Color(0xFFFFE066),
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            if (!hasPermission) {
                Text(
                    text = "Cần bật quyền \"Hiển thị trên ứng dụng khác\" để hiện phụ đề Live và bảng dịch song ngữ.",
                    color = Color(0xFFAAB4C4),
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = onGrantClick,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFFFE066),
                        contentColor = Color(0xFF10131A)
                    )
                ) {
                    Text("Cấp quyền Overlay", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Tự mở phụ đề nổi khi nghe Live",
                        color = Color(0xFFD5DCE6),
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = autoOpenOverlay,
                        onCheckedChange = onAutoOpenChanged,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF10131A),
                            checkedTrackColor = Color(0xFF7BE0A8)
                        )
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Hiện bản dịch tiếng Việt câu trước",
                            color = Color(0xFFD5DCE6),
                            fontSize = 13.sp
                        )
                        Text(
                            text = "Hiển thị thêm nghĩa tiếng Việt của câu hoàn thiện phía trước trên khung Live",
                            color = Color(0xFF8C97AA),
                            fontSize = 11.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = showPrevViTranslation,
                        onCheckedChange = onShowPrevViChanged,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF10131A),
                            checkedTrackColor = Color(0xFF7BE0A8)
                        )
                    )
                }

                if (isCapturing) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(onClick = onToggleOverlayNow) {
                        Text(
                            text = if (isOverlayVisible) "Ẩn cửa sổ nổi tạm thời" else "Hiện lại cửa sổ nổi",
                            color = Color.White,
                            fontSize = 13.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Mẹo Xiaomi/Redmi: vào Cài đặt → Ứng dụng → SubTap → Tiết kiệm pin → Không hạn chế để không bị tắt ngang.",
                    color = Color(0xFF7D8798),
                    fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
private fun VoskModelCard(
    state: VoskModelState,
    onDownload: () -> Unit,
    onImportZip: () -> Unit,
    onDelete: () -> Unit
) {
    val accent = when (state) {
        is VoskModelState.Ready -> Color(0xFF7BE0A8)
        is VoskModelState.Error -> Color(0xFFFF9B9B)
        is VoskModelState.Downloading, is VoskModelState.Extracting -> Color(0xFF9EC5FE)
        is VoskModelState.NotInstalled -> Color(0xFFFFE066)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF181D27)),
        border = BorderStroke(1.dp, Color(0xFF2D3548))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Mô hình nghe tiếng Anh (Vosk)",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = when (state) {
                        is VoskModelState.Ready -> "Sẵn sàng"
                        is VoskModelState.Downloading -> "Đang tải"
                        is VoskModelState.Extracting -> "Giải nén"
                        is VoskModelState.Error -> "Lỗi"
                        is VoskModelState.NotInstalled -> "Chưa tải"
                    },
                    color = accent,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            when (state) {
                is VoskModelState.NotInstalled -> {
                    Text(
                        text = "Cần tải 1 lần (~40 MB) để biến lời nói trong video/livestream thành chữ trực tiếp offline.",
                        color = Color(0xFFAAB4C4),
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onDownload,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFFFE066),
                                contentColor = Color(0xFF10131A)
                            )
                        ) {
                            Text("Tải Vosk EN (~40 MB)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        }
                        OutlinedButton(onClick = onImportZip) {
                            Text("Chọn ZIP", color = Color.White, fontSize = 13.sp)
                        }
                    }
                }
                is VoskModelState.Downloading -> {
                    Text(text = state.label, color = accent, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(8.dp))
                    if (state.progressPercent != null) {
                        LinearProgressIndicator(
                            progress = { state.progressPercent / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = Color(0xFF9EC5FE),
                            trackColor = Color(0xFF252C3B)
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = Color(0xFF9EC5FE),
                            trackColor = Color(0xFF252C3B)
                        )
                    }
                }
                is VoskModelState.Extracting -> {
                    Text(
                        text = "Đang giải nén mô hình vào bộ nhớ máy...",
                        color = accent,
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = Color(0xFF9EC5FE),
                        trackColor = Color(0xFF252C3B)
                    )
                }
                is VoskModelState.Ready -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "● Đã cài đặt offline — sẵn sàng nghe trực tiếp",
                            color = Color(0xFF7BE0A8),
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onDelete) {
                            Text("Xóa", color = Color(0xFF9AA4B2), fontSize = 12.sp)
                        }
                    }
                }
                is VoskModelState.Error -> {
                    Text(text = state.message, color = accent, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onDownload,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFFFE066),
                                contentColor = Color(0xFF10131A)
                            )
                        ) {
                            Text("Thử tải lại", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        }
                        OutlinedButton(onClick = onImportZip) {
                            Text("Chọn ZIP", color = Color.White, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioCaptureTestCard(
    state: AudioCaptureState,
    isVoskReady: Boolean,
    willShowOverlay: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val isLiveSubActive = state.isCapturing && state.activeMode == CaptureMode.LIVE_SUB
    val accentColor = when {
        state.errorMessage != null -> Color(0xFFFF9B9B)
        isLiveSubActive && state.hasDetectedAudio -> Color(0xFF7BE0A8)
        isLiveSubActive -> Color(0xFF9EC5FE)
        else -> Color(0xFFAAB4C4)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF181D27)),
        border = BorderStroke(1.dp, Color(0xFF2D3548))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Nghe & dịch Live (TikTok / YouTube)",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (isLiveSubActive) "Đang chạy • ${state.elapsedSeconds}s" else "Đang tắt",
                    color = accentColor,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = if (state.activeMode == CaptureMode.LIVE_SUB || !state.isCapturing) {
                    state.statusMessage
                } else {
                    "Đang chạy chế độ Dịch Màn Hình ở trên"
                },
                color = accentColor,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "Nhận diện: ${state.sttStatus}",
                color = if (isVoskReady) Color(0xFF9EC5FE) else Color(0xFF8C97AA),
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(10.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF252C3B))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(if (isLiveSubActive) state.normalizedLevel.coerceIn(0f, 1f) else 0f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (state.currentDb > -45f) Color(0xFF7BE0A8) else Color(0xFF60708D))
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Hiện tại: ${state.currentDb.toInt()} dB",
                    color = Color(0xFF8C97AA),
                    fontSize = 11.sp
                )
                Text(
                    text = buildString {
                        append("Đỉnh: ${state.peakDb.toInt()} dB")
                        if (state.lastSampleRate > 0) append(" • ${state.lastSampleRate} Hz")
                    },
                    color = if (state.hasDetectedAudio) Color(0xFF7BE0A8) else Color(0xFF8C97AA),
                    fontSize = 11.sp,
                    fontWeight = if (state.hasDetectedAudio) FontWeight.SemiBold else FontWeight.Normal
                )
            }

            if (state.recentLevels.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    val padded = List((24 - state.recentLevels.size).coerceAtLeast(0)) { 0f } +
                        state.recentLevels
                    padded.forEach { lvl ->
                        val barColor = if (lvl > 0.25f) Color(0xFF7BE0A8) else Color(0xFF4B5568)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height((lvl * 26f).coerceAtLeast(2f).dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(barColor)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (!isLiveSubActive) {
                Button(
                    onClick = onStart,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2D6CDF),
                        contentColor = Color.White
                    )
                ) {
                    Text(
                        text = when {
                            isVoskReady && willShowOverlay -> "Bắt đầu & bật phụ đề nổi"
                            isVoskReady -> "Bắt đầu nghe & dịch Live"
                            else -> "Bắt đầu thu thử âm lượng"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Khung Live mặc định cao 2/5 màn hình, ghim cố định vị trí chữ mới và kéo ⤡ chỉnh cỡ tự do.",
                    color = Color(0xFF7D8798),
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center
                )
            } else {
                OutlinedButton(
                    onClick = onStop,
                    border = BorderStroke(1.dp, Color(0xFFFF9B9B))
                ) {
                    Text("⏹ Dừng nghe & chốt câu", color = Color(0xFFFF9B9B), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun TranscriptHistoryCard(
    items: List<TranscriptHistoryItem>,
    onClear: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF181D27)),
        border = BorderStroke(1.dp, Color(0xFF2D3548))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Câu vừa nghe gần đây (${items.size})",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(
                    onClick = onClear,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text("Xóa", color = Color(0xFF9AA4B2), fontSize = 12.sp)
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            items.forEachIndexed { idx, item ->
                if (idx > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                            .height(1.dp)
                            .background(Color(0xFF262E3F))
                    )
                }
                Text(
                    text = item.english,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                if (item.vietnamese.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = item.vietnamese,
                        color = Color(0xFFAAB4C4),
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelStatusBanner(
    status: ModelStatus,
    onRetry: () -> Unit
) {
    val (bgColor, textColor, label) = when (status) {
        is ModelStatus.Idle -> Triple(
            Color(0xFF232936),
            Color(0xFFAAB4C4),
            "Đang khởi tạo bộ dịch 2 chiều Anh ⇄ Việt..."
        )
        is ModelStatus.Downloading -> Triple(
            Color(0xFF263044),
            Color(0xFF9EC5FE),
            "Đang tải gói dịch offline Anh ⇄ Việt (~30 MB, chỉ 1 lần)..."
        )
        is ModelStatus.Ready -> Triple(
            Color(0xFF1A3327),
            Color(0xFF7BE0A8),
            "● Đã sẵn sàng dịch offline (Anh ⇄ Việt)"
        )
        is ModelStatus.Error -> Triple(
            Color(0xFF3A2024),
            Color(0xFFFF9B9B),
            status.message
        )
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(bgColor)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (status is ModelStatus.Downloading) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = textColor
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = label,
            color = textColor,
            fontSize = 12.sp,
            textAlign = TextAlign.Center
        )
        if (status is ModelStatus.Error) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Thử lại",
                color = Color(0xFFFFE066),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable { onRetry() }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InteractiveSubtitleBox(
    utteranceId: Long,
    stableEnglish: String,
    liveTailEnglish: String,
    vietnameseTranslation: String,
    isVietnameseDraft: Boolean,
    isFrozen: Boolean,
    isTtsReady: Boolean,
    modelStatus: ModelStatus,
    savedWordIds: Set<String>,
    wordTranslationCache: MutableMap<String, String>,
    translateWord: suspend (String) -> String,
    onSpeakWord: (String) -> Unit,
    onToggleSaveWord: (SavedVocabItem) -> Boolean,
    onLookupStart: () -> Unit,
    onLookupEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val styledTokens = remember(stableEnglish, liveTailEnglish) {
        val stable = SharedWordDictionary.tokenizeSentence(stableEnglish)
            .map { StyledWordToken(it, isLiveTail = false) }
        val tail = SharedWordDictionary.tokenizeSentence(liveTailEnglish)
            .map { StyledWordToken(it, isLiveTail = true) }
        stable + tail
    }

    val currentSentenceFull = remember(stableEnglish, liveTailEnglish) {
        listOf(stableEnglish, liveTailEnglish).filter { it.isNotBlank() }.joinToString(" ")
    }

    var selectedIndex by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(utteranceId, isFrozen) {
        if (!isFrozen) {
            selectedIndex = null
        }
    }

    val density = LocalDensity.current
    val gapPx = with(density) { 8.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }
    val positionProvider = remember(gapPx, marginPx) {
        WordPopupPositionProvider(gapPx = gapPx, screenMarginPx = marginPx)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xD9000000))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (isFrozen) {
            Text(
                text = "⏸ Đang giữ câu để tra từ",
                color = Color(0xFFFFE066),
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x2EFFEA66))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        if (styledTokens.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                styledTokens.forEachIndexed { index, styled ->
                    val token = styled.token
                    val isSelected = selectedIndex == index
                    val isClickable = token.lookupKey.isNotEmpty()

                    Box {
                        Text(
                            text = token.display,
                            color = when {
                                isSelected -> Color(0xFFFFE066)
                                styled.isLiveTail -> Color(0xFF9EC5FE)
                                else -> Color.White
                            },
                            fontSize = 18.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    if (isSelected) Color(0x44FFE066) else Color.Transparent
                                )
                                .clickable(enabled = isClickable) {
                                    if (isSelected) {
                                        selectedIndex = null
                                        onLookupEnd()
                                    } else {
                                        selectedIndex = index
                                        onLookupStart()
                                    }
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        )

                        if (isSelected) {
                            val dictEntry = SharedWordDictionary.lookupWord(token.lookupKey)
                            var mlMeaning by remember(token.lookupKey, modelStatus) {
                                mutableStateOf(wordTranslationCache[token.lookupKey])
                            }
                            var isTranslatingWord by remember(token.lookupKey, modelStatus) {
                                mutableStateOf(false)
                            }

                            LaunchedEffect(token.lookupKey, modelStatus) {
                                if (dictEntry == null &&
                                    mlMeaning == null &&
                                    modelStatus is ModelStatus.Ready
                                ) {
                                    isTranslatingWord = true
                                    val result = translateWord(token.lookupKey)
                                    if (result.isNotBlank()) {
                                        wordTranslationCache[token.lookupKey] = result
                                        mlMeaning = result
                                    }
                                    isTranslatingWord = false
                                }
                            }

                            val resolvedMeaning = dictEntry?.meaning ?: mlMeaning.orEmpty()
                            val isSaved = token.lookupKey in savedWordIds

                            Popup(
                                popupPositionProvider = positionProvider,
                                onDismissRequest = {
                                    selectedIndex = null
                                    onLookupEnd()
                                },
                                properties = PopupProperties(focusable = true)
                            ) {
                                WordTranslationPopupCard(
                                    queryWord = token.lookupKey,
                                    entry = dictEntry,
                                    mlMeaning = mlMeaning,
                                    isTranslating = isTranslatingWord,
                                    isModelReady = modelStatus is ModelStatus.Ready,
                                    isTtsReady = isTtsReady,
                                    isSaved = isSaved,
                                    canSave = resolvedMeaning.isNotBlank(),
                                    onSpeak = { onSpeakWord(dictEntry?.word ?: token.lookupKey) },
                                    onToggleSave = {
                                        if (resolvedMeaning.isNotBlank()) {
                                            onToggleSaveWord(
                                                SavedVocabItem(
                                                    id = token.lookupKey,
                                                    word = dictEntry?.word ?: token.lookupKey,
                                                    ipa = dictEntry?.ipa.orEmpty(),
                                                    partOfSpeech = dictEntry?.partOfSpeech.orEmpty(),
                                                    meaning = resolvedMeaning,
                                                    exampleSentence = currentSentenceFull
                                                )
                                            )
                                        }
                                    },
                                    onDismiss = {
                                        selectedIndex = null
                                        onLookupEnd()
                                    }
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        Text(
            text = vietnameseTranslation,
            color = if (isVietnameseDraft) Color(0xFFAAB6C8) else Color(0xFFE4E9F2),
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun WordTranslationPopupCard(
    queryWord: String,
    entry: WordEntry?,
    mlMeaning: String?,
    isTranslating: Boolean,
    isModelReady: Boolean,
    isTtsReady: Boolean,
    isSaved: Boolean,
    canSave: Boolean,
    onSpeak: () -> Unit,
    onToggleSave: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier.widthIn(min = 235.dp, max = 305.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1F2430)),
        border = BorderStroke(1.dp, Color(0xFF394154)),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = entry?.word ?: queryWord,
                    color = Color(0xFFFFE066),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(text = "✕", color = Color(0xFF9AA4B2), fontSize = 14.sp)
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            when {
                entry != null -> {
                    Text(
                        text = "${entry.ipa}  •  ${entry.partOfSpeech}",
                        color = Color(0xFFAAB4C4),
                        fontSize = 13.sp,
                        fontStyle = FontStyle.Italic
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = entry.meaning,
                        color = Color.White,
                        fontSize = 15.sp
                    )
                }
                isTranslating -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFFFFE066)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Đang dịch bằng ML Kit...",
                            color = Color(0xFFD5DCE6),
                            fontSize = 13.sp
                        )
                    }
                }
                !mlMeaning.isNullOrBlank() -> {
                    Text(
                        text = "Dịch offline (ML Kit)",
                        color = Color(0xFF7BE0A8),
                        fontSize = 11.sp,
                        fontStyle = FontStyle.Italic
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = mlMeaning,
                        color = Color.White,
                        fontSize = 15.sp
                    )
                }
                !isModelReady -> {
                    Text(
                        text = "Chưa tải xong gói dịch Anh ⇄ Việt. Hãy chờ thanh trạng thái chuyển xanh rồi chạm lại.",
                        color = Color(0xFFD5DCE6),
                        fontSize = 13.sp
                    )
                }
                else -> {
                    Text(
                        text = "Chưa có nghĩa cho từ này.",
                        color = Color(0xFFD5DCE6),
                        fontSize = 13.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = onSpeak,
                    enabled = isTtsReady,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF2B3242))
                ) {
                    Text(
                        text = if (isTtsReady) "🔊 Nghe" else "Đang nạp loa",
                        color = if (isTtsReady) Color(0xFF9EC5FE) else Color(0xFF7D8798),
                        fontSize = 12.sp
                    )
                }

                TextButton(
                    onClick = onToggleSave,
                    enabled = canSave,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (isSaved) Color(0xFF1D382B) else Color(0xFF2B3242))
                ) {
                    Text(
                        text = if (isSaved) "✓ Đã lưu" else "⭐ Lưu vào sổ",
                        color = when {
                            !canSave -> Color(0xFF7D8798)
                            isSaved -> Color(0xFF7BE0A8)
                            else -> Color(0xFFFFE066)
                        },
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}
