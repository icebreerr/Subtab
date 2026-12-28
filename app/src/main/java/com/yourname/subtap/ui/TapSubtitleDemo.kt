package com.yourname.subtap.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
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
import com.yourname.subtap.engine.AudioCaptureHub
import com.yourname.subtap.engine.AudioCaptureService
import com.yourname.subtap.engine.AudioCaptureState
import com.yourname.subtap.engine.LiveSubtitleController
import com.yourname.subtap.engine.ModelStatus
import com.yourname.subtap.engine.OfflineEnViTranslator
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Cấu trúc một mục từ — Chặng sau sẽ nạp từ cơ sở dữ liệu SQLite đầy đủ. */
data class WordEntry(
    val word: String,
    val ipa: String,
    val partOfSpeech: String,
    val meaning: String
)

data class WordToken(
    val display: String,
    val lookupKey: String
)

private data class StyledWordToken(
    val token: WordToken,
    val isLiveTail: Boolean
)

private val demoDictionary = mapOf(
    "i" to WordEntry("I", "/aɪ/", "pron.", "tôi, mình"),
    "can't" to WordEntry("can't", "/kænt/", "modal v.", "không thể (cannot)"),
    "believe" to WordEntry("believe", "/bɪˈliːv/", "v.", "tin tưởng, cho rằng"),
    "it's" to WordEntry("it's", "/ɪts/", "contr.", "nó là / nó đang (it is, it has)"),
    "already" to WordEntry("already", "/ɔːlˈredi/", "adv.", "đã, rồi"),
    "work" to WordEntry("work", "/wɜːrk/", "v.", "hoạt động, làm việc"),
    "really" to WordEntry("really", "/ˈrɪəli/", "adv.", "thực sự"),
    "smoothly" to WordEntry("smoothly", "/ˈsmuːðli/", "adv.", "một cách mượt mà, trơn tru")
)

private val demoLiveSentences = listOf(
    "Welcome back to the livestream, everyone! I really appreciate you joining tonight.",
    "If you can't understand a fast speaker, just tap any word right on the screen.",
    "Actually, my headphones are working smoothly even with loud background music.",
    "Leave a comment below if you want to practice English pronunciation together!"
)

fun tokenizeSentence(sentence: String): List<WordToken> {
    return sentence
        .trim()
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }
        .map { raw ->
            val cleaned = raw
                .trim { !it.isLetterOrDigit() && it != '\'' && it != '’' }
                .replace('’', '\'')
                .lowercase()
            WordToken(display = raw, lookupKey = cleaned)
        }
}

fun lookupDemoWord(
    key: String,
    dictionary: Map<String, WordEntry>
): WordEntry? {
    dictionary[key]?.let { return it }
    val candidates = listOfNotNull(
        if (key.endsWith("ing") && key.length > 4) key.removeSuffix("ing") else null,
        if (key.endsWith("ing") && key.length > 4) key.removeSuffix("ing") + "e" else null,
        if (key.endsWith("ed") && key.length > 3) key.removeSuffix("ed") else null,
        if (key.endsWith("ed") && key.length > 3) key.removeSuffix("ed") + "e" else null,
        if (key.endsWith("es") && key.length > 3) key.removeSuffix("es") else null,
        if (key.endsWith("s") && key.length > 2) key.removeSuffix("s") else null
    )
    return candidates.firstNotNullOfOrNull { dictionary[it] }
}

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
    val scope = rememberCoroutineScope()

    val translator = remember { OfflineEnViTranslator() }
    val modelStatus by translator.modelStatus.collectAsState()
    val captureState by AudioCaptureHub.state.collectAsState()

    val controller = remember(scope, translator) {
        LiveSubtitleController(
            scope = scope,
            translateEnToVi = { text -> translator.translate(text) }
        )
    }
    val liveState by controller.uiState.collectAsState()

    val wordTranslationCache = remember { mutableStateMapOf<String, String>() }

    // Bộ xin quyền thu âm nội bộ (MediaProjection)
    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AudioCaptureService.start(context, result.resultCode, data)
        } else {
            AudioCaptureHub.setMessage("Bạn đã hủy cấp quyền chia sẻ âm thanh.")
        }
    }

    val startProjectionPrompt: () -> Unit = {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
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

    val onStartCaptureClick: () -> Unit = {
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

    // Khởi tạo bộ đọc tiếng Anh (TextToSpeech)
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

    LaunchedEffect(translator) {
        translator.ensureModelDownloaded()
    }

    // Chế độ xem: false = câu mẫu tĩnh, true = giả lập livestream chạy từng từ
    var isLiveMode by remember { mutableStateOf(false) }
    var isLivePlaying by remember { mutableStateOf(false) }
    var simSentenceIndex by remember { mutableIntStateOf(0) }
    var simWordIndex by remember { mutableIntStateOf(1) }
    var simulationRunId by remember { mutableIntStateOf(0) }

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

    LaunchedEffect(isLiveMode, isLivePlaying, simulationRunId) {
        if (!isLiveMode || !isLivePlaying) return@LaunchedEffect
        for (sIdx in simSentenceIndex until demoLiveSentences.size) {
            val sentence = demoLiveSentences[sIdx]
            val words = sentence.split(Regex("\\s+"))
            val startWord = if (sIdx == simSentenceIndex) simWordIndex else 1
            for (wIdx in startWord..words.size) {
                simSentenceIndex = sIdx
                simWordIndex = wIdx
                controller.onPartialSpeech(words.take(wIdx).joinToString(" "))
                delay(260L)
            }
            controller.onFinalSpeech(sentence)
            simSentenceIndex = sIdx + 1
            simWordIndex = 1
            delay(1200L)
        }
        isLivePlaying = false
    }

    val speakWord: (String) -> Unit = { word ->
        if (isTtsReady && word.isNotBlank()) {
            ttsRef.value?.speak(word, TextToSpeech.QUEUE_FLUSH, null, "subtap_word")
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF10131A)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "SubTap v0.3",
                color = Color(0xFFFFE066),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(10.dp))

            ModelStatusBanner(
                status = modelStatus,
                onRetry = {
                    scope.launch { translator.ensureModelDownloaded() }
                }
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Thẻ kiểm tra thu âm thanh nội bộ (Chặng 3)
            AudioCaptureTestCard(
                state = captureState,
                onStart = onStartCaptureClick,
                onStop = { AudioCaptureService.stop(context) }
            )

            Spacer(modifier = Modifier.height(22.dp))

            Text(
                text = if (isLiveMode) {
                    "Chế độ giả lập Live: chạm từ bất kỳ để giữ câu & xem nghĩa"
                } else {
                    "Chạm vào bất kỳ từ tiếng Anh nào để dịch & nghe phát âm"
                },
                color = Color(0xFF9AA4B2),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(12.dp))

            if (isLiveMode && liveState.previousLine != null) {
                val prev = liveState.previousLine!!
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = prev.english,
                        color = Color(0xFF7D8798),
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                    if (prev.vietnamese.isNotBlank()) {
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

            if (isLiveMode) {
                val displayedVi = when {
                    liveState.vietnameseDraft.isNotBlank() -> liveState.vietnameseDraft
                    liveState.fullEnglishText.isBlank() -> "Bấm \"Phát live\" để chạy phụ đề từng từ..."
                    modelStatus is ModelStatus.Downloading -> "Đang tải gói dịch Anh–Việt..."
                    modelStatus is ModelStatus.Ready -> "Đang dịch..."
                    else -> "Cần tải gói dịch Anh–Việt để dịch tự động."
                }
                InteractiveSubtitleBox(
                    utteranceId = liveState.utteranceId,
                    stableEnglish = liveState.stableEnglish,
                    liveTailEnglish = liveState.liveTailEnglish,
                    vietnameseTranslation = displayedVi,
                    isVietnameseDraft = !liveState.isTranslationFinal && liveState.vietnameseDraft.isNotBlank(),
                    isFrozen = liveState.isFrozenForLookup,
                    isTtsReady = isTtsReady,
                    modelStatus = modelStatus,
                    wordTranslationCache = wordTranslationCache,
                    translateWord = { translator.translate(it) },
                    onSpeakWord = speakWord,
                    onLookupStart = { controller.freezeForWordLookup() },
                    onLookupEnd = { controller.resumeLive() }
                )
            } else {
                InteractiveSubtitleBox(
                    utteranceId = 0L,
                    stableEnglish = staticEnglish,
                    liveTailEnglish = "",
                    vietnameseTranslation = staticVietnamese,
                    isVietnameseDraft = false,
                    isFrozen = false,
                    isTtsReady = isTtsReady,
                    modelStatus = modelStatus,
                    wordTranslationCache = wordTranslationCache,
                    translateWord = { translator.translate(it) },
                    onSpeakWord = speakWord,
                    onLookupStart = {},
                    onLookupEnd = {}
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!isLiveMode) {
                    Button(
                        onClick = {
                            isLiveMode = true
                            simSentenceIndex = 0
                            simWordIndex = 1
                            controller.reset()
                            simulationRunId++
                            isLivePlaying = true
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFFFE066),
                            contentColor = Color(0xFF10131A)
                        )
                    ) {
                        Text("▶ Thử chạy Live", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Button(
                        onClick = {
                            if (simSentenceIndex >= demoLiveSentences.size) {
                                simSentenceIndex = 0
                                simWordIndex = 1
                                controller.reset()
                                simulationRunId++
                                isLivePlaying = true
                            } else {
                                isLivePlaying = !isLivePlaying
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFFFE066),
                            contentColor = Color(0xFF10131A)
                        )
                    ) {
                        Text(
                            text = when {
                                isLivePlaying -> "⏸ Tạm dừng"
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
                            controller.reset()
                            simulationRunId++
                            isLivePlaying = true
                        }
                    ) {
                        Text("↻ Lại", color = Color.White)
                    }

                    TextButton(
                        onClick = {
                            isLivePlaying = false
                            controller.resumeLive()
                            isLiveMode = false
                        }
                    ) {
                        Text("Câu mẫu", color = Color(0xFF9AA4B2))
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioCaptureTestCard(
    state: AudioCaptureState,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val accentColor = when {
        state.errorMessage != null -> Color(0xFFFF9B9B)
        state.hasDetectedAudio -> Color(0xFF7BE0A8)
        state.isCapturing -> Color(0xFF9EC5FE)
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
                    text = "Thu âm thanh nội bộ",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (state.isCapturing) "Đang chạy • ${state.elapsedSeconds}s" else "Đang tắt",
                    color = accentColor,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = state.statusMessage,
                color = accentColor,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(10.dp))

            // Thanh đo mức âm lượng trực tiếp (-60 dB .. 0 dB)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF252C3B))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(state.normalizedLevel.coerceIn(0f, 1f))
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
                    text = "Đỉnh (Peak): ${state.peakDb.toInt()} dB",
                    color = if (state.hasDetectedAudio) Color(0xFF7BE0A8) else Color(0xFF8C97AA),
                    fontSize = 11.sp,
                    fontWeight = if (state.hasDetectedAudio) FontWeight.SemiBold else FontWeight.Normal
                )
            }

            // 24 vạch lịch sử âm lượng gần nhất (giúp xem lại ngay khi chuyển từ app video về)
            if (state.recentLevels.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(28.dp),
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
                                .height((lvl * 28f).coerceAtLeast(2f).dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(barColor)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (!state.isCapturing) {
                Button(
                    onClick = onStart,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2D6CDF),
                        contentColor = Color.White
                    )
                ) {
                    Text("Bắt đầu thu âm nội bộ", fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Bấm bắt đầu → chọn \"Toàn màn hình\" → sang YouTube/TikTok mở video 5–10 giây rồi quay lại xem Peak dB.",
                    color = Color(0xFF7D8798),
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center
                )
            } else {
                OutlinedButton(
                    onClick = onStop,
                    border = BorderStroke(1.dp, Color(0xFFFF9B9B))
                ) {
                    Text("⏹ Dừng thu âm", color = Color(0xFFFF9B9B), fontWeight = FontWeight.SemiBold)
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
            "Đang khởi tạo bộ dịch Anh–Việt..."
        )
        is ModelStatus.Downloading -> Triple(
            Color(0xFF263044),
            Color(0xFF9EC5FE),
            "Đang tải gói dịch offline (~30 MB, chỉ 1 lần)..."
        )
        is ModelStatus.Ready -> Triple(
            Color(0xFF1A3327),
            Color(0xFF7BE0A8),
            "● Đã sẵn sàng dịch offline (Anh → Việt)"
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
    wordTranslationCache: MutableMap<String, String>,
    translateWord: suspend (String) -> String,
    onSpeakWord: (String) -> Unit,
    onLookupStart: () -> Unit,
    onLookupEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val styledTokens = remember(stableEnglish, liveTailEnglish) {
        val stable = tokenizeSentence(stableEnglish).map { StyledWordToken(it, isLiveTail = false) }
        val tail = tokenizeSentence(liveTailEnglish).map { StyledWordToken(it, isLiveTail = true) }
        stable + tail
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
                            val dictEntry = lookupDemoWord(token.lookupKey, demoDictionary)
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
                                    onSpeak = { onSpeakWord(dictEntry?.word ?: token.lookupKey) },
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
    onSpeak: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier.widthIn(min = 225.dp, max = 300.dp),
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = entry?.word ?: queryWord,
                        color = Color(0xFFFFE066),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        onClick = onSpeak,
                        enabled = isTtsReady,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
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
                }
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(text = "✕", color = Color(0xFF9AA4B2), fontSize = 14.sp)
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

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
                        text = "Chưa tải xong gói dịch Anh–Việt. Hãy chờ thanh trạng thái chuyển xanh rồi chạm lại.",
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
        }
    }
}
