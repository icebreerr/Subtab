package com.yourname.subtap.engine

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface ModelStatus {
    data object Idle : ModelStatus
    data object Downloading : ModelStatus
    data object Ready : ModelStatus
    data class Error(val message: String) : ModelStatus
}

private suspend fun Task<Void>.awaitVoid() = suspendCancellableCoroutine<Unit> { cont ->
    addOnSuccessListener { if (cont.isActive) cont.resume(Unit) }
    addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
    addOnCanceledListener { if (cont.isActive) cont.cancel() }
}

private suspend fun Task<String>.awaitString(): String = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result ?: "")
    }
    addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
    addOnCanceledListener { if (cont.isActive) cont.cancel() }
}

/** Bộ dịch Anh -> Việt chạy trên thiết bị bằng Google ML Kit. */
class OfflineEnViTranslator {
    private val options = TranslatorOptions.Builder()
        .setSourceLanguage(TranslateLanguage.ENGLISH)
        .setTargetLanguage(TranslateLanguage.VIETNAMESE)
        .build()

    private val translator = Translation.getClient(options)
    private var isClosed = false

    private val _modelStatus = MutableStateFlow<ModelStatus>(ModelStatus.Idle)
    val modelStatus: StateFlow<ModelStatus> = _modelStatus.asStateFlow()

    suspend fun ensureModelDownloaded() {
        if (isClosed || _modelStatus.value is ModelStatus.Downloading) return
        if (_modelStatus.value is ModelStatus.Ready) return
        _modelStatus.value = ModelStatus.Downloading
        try {
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).awaitVoid()
            if (!isClosed) {
                _modelStatus.value = ModelStatus.Ready
            }
        } catch (e: Exception) {
            if (!isClosed) {
                _modelStatus.value = ModelStatus.Error(
                    e.localizedMessage ?: "Không tải được gói dịch Anh–Việt. Hãy kiểm tra mạng."
                )
            }
        }
    }

    suspend fun translate(text: String): String {
        val cleaned = text.trim()
        if (isClosed || cleaned.isEmpty() || _modelStatus.value !is ModelStatus.Ready) {
            return ""
        }
        return try {
            translator.translate(cleaned).awaitString()
        } catch (_: Exception) {
            ""
        }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        translator.close()
    }
}

data class CompletedLine(
    val utteranceId: Long,
    val english: String,
    val vietnamese: String
)

data class LiveSubtitleState(
    val utteranceId: Long = 0L,
    val previousLine: CompletedLine? = null,
    val stableEnglish: String = "",
    val liveTailEnglish: String = "",
    val vietnameseDraft: String = "",
    val isTranslationFinal: Boolean = false,
    val isFrozenForLookup: Boolean = false,
    val isManuallyPaused: Boolean = false
) {
    val fullEnglishText: String
        get() = listOf(stableEnglish, liveTailEnglish)
            .filter { it.isNotBlank() }
            .joinToString(" ")

    val isEffectivelyFrozen: Boolean
        get() = isFrozenForLookup || isManuallyPaused
}

/**
 * Điều phối chữ chạy từng từ (streaming) + dịch cuốn chiếu:
 * - Tách riêng isFrozenForLookup (tự động khi chạm từ) và isManuallyPaused (người dùng bấm tạm dừng).
 */
class LiveSubtitleController(
    private val scope: CoroutineScope,
    private val translateEnToVi: suspend (String) -> String,
    private val translationIntervalMs: Long = 350L,
    private val minWordsToTranslate: Int = 2,
    private val liveTailWordCount: Int = 3
) {
    private var latestState = LiveSubtitleState()
    private val _uiState = MutableStateFlow(LiveSubtitleState())
    val uiState: StateFlow<LiveSubtitleState> = _uiState.asStateFlow()

    private var lastEventWasFinal = true
    private var revision = 0L
    private var lastTranslatedUtt = -1L
    private var lastTranslatedText = ""
    private var lastTranslatedRevision = 0L
    private var lastTranslateTimeMs = 0L
    private var rollingTranslationJob: Job? = null

    fun onPartialSpeech(partial: String) {
        val cleaned = partial.trim()
        if (cleaned.isEmpty()) return

        if (lastEventWasFinal) {
            val prev = if (latestState.fullEnglishText.isNotBlank()) {
                CompletedLine(
                    utteranceId = latestState.utteranceId,
                    english = latestState.fullEnglishText,
                    vietnamese = latestState.vietnameseDraft
                )
            } else {
                latestState.previousLine
            }
            latestState = LiveSubtitleState(
                utteranceId = latestState.utteranceId + 1,
                previousLine = prev,
                isTranslationFinal = false
            )
            lastEventWasFinal = false
            lastTranslatedText = ""
        }

        val words = cleaned.split(Regex("\\s+"))
        val (stable, tail) = if (words.size > liveTailWordCount) {
            val splitAt = words.size - liveTailWordCount
            words.take(splitAt).joinToString(" ") to
                words.drop(splitAt).joinToString(" ")
        } else {
            "" to cleaned
        }

        latestState = latestState.copy(
            stableEnglish = stable,
            liveTailEnglish = tail,
            isTranslationFinal = false
        )
        revision++

        pushToUiIfNotFrozen()
        ensureRollingTranslationLoop()
    }

    fun onFinalSpeech(finalText: String) {
        val cleaned = finalText.trim()
        if (cleaned.isEmpty()) return

        val targetUtt = if (lastEventWasFinal) latestState.utteranceId + 1 else latestState.utteranceId
        val prev = if (lastEventWasFinal && latestState.fullEnglishText.isNotBlank()) {
            CompletedLine(
                utteranceId = latestState.utteranceId,
                english = latestState.fullEnglishText,
                vietnamese = latestState.vietnameseDraft
            )
        } else {
            latestState.previousLine
        }
        val keptDraft = if (!lastEventWasFinal) latestState.vietnameseDraft else ""

        latestState = LiveSubtitleState(
            utteranceId = targetUtt,
            previousLine = prev,
            stableEnglish = cleaned,
            liveTailEnglish = "",
            vietnameseDraft = keptDraft,
            isTranslationFinal = false
        )
        lastEventWasFinal = true
        revision++
        rollingTranslationJob?.cancel()
        pushToUiIfNotFrozen()

        scope.launch {
            val translated = translateEnToVi(cleaned)
            if (translated.isBlank()) return@launch
            if (latestState.utteranceId == targetUtt) {
                latestState = latestState.copy(
                    vietnameseDraft = translated,
                    isTranslationFinal = true
                )
            } else if (latestState.previousLine?.utteranceId == targetUtt) {
                latestState = latestState.copy(
                    previousLine = latestState.previousLine?.copy(vietnamese = translated)
                )
            }
            pushToUiIfNotFrozen()
        }
    }

    fun freezeForWordLookup() {
        _uiState.update { it.copy(isFrozenForLookup = true) }
    }

    fun resumeLive() {
        val manualPaused = _uiState.value.isManuallyPaused
        if (manualPaused) {
            _uiState.update { it.copy(isFrozenForLookup = false) }
        } else {
            _uiState.value = latestState.copy(
                isFrozenForLookup = false,
                isManuallyPaused = false
            )
        }
    }

    fun setManualPaused(paused: Boolean) {
        if (paused) {
            _uiState.update { it.copy(isManuallyPaused = true) }
        } else {
            val lookupFrozen = _uiState.value.isFrozenForLookup
            if (lookupFrozen) {
                _uiState.update { it.copy(isManuallyPaused = false) }
            } else {
                _uiState.value = latestState.copy(
                    isFrozenForLookup = false,
                    isManuallyPaused = false
                )
            }
        }
    }

    fun reset() {
        rollingTranslationJob?.cancel()
        rollingTranslationJob = null
        latestState = LiveSubtitleState()
        _uiState.value = LiveSubtitleState()
        lastEventWasFinal = true
        revision = 0L
        lastTranslatedUtt = -1L
        lastTranslatedText = ""
        lastTranslatedRevision = 0L
        lastTranslateTimeMs = 0L
    }

    private fun pushToUiIfNotFrozen() {
        val cur = _uiState.value
        if (!cur.isFrozenForLookup && !cur.isManuallyPaused) {
            _uiState.value = latestState.copy(
                isFrozenForLookup = false,
                isManuallyPaused = false
            )
        }
    }

    private fun ensureRollingTranslationLoop() {
        if (rollingTranslationJob?.isActive == true) return
        rollingTranslationJob = scope.launch {
            while (!lastEventWasFinal && lastTranslatedRevision < revision) {
                val elapsed = System.currentTimeMillis() - lastTranslateTimeMs
                val waitMs = (translationIntervalMs - elapsed).coerceAtLeast(0L)
                if (waitMs > 0L) delay(waitMs)

                val snapUtt = latestState.utteranceId
                val snapRev = revision
                val snapText = latestState.fullEnglishText

                if (lastEventWasFinal || snapText.isBlank()) break
                val wordCount = snapText.split(Regex("\\s+")).size
                if (wordCount < minWordsToTranslate) {
                    lastTranslatedRevision = snapRev
                    break
                }
                if (snapUtt == lastTranslatedUtt && snapText == lastTranslatedText) {
                    lastTranslatedRevision = snapRev
                    continue
                }

                lastTranslateTimeMs = System.currentTimeMillis()
                val translated = translateEnToVi(snapText)
                lastTranslatedUtt = snapUtt
                lastTranslatedText = snapText
                lastTranslatedRevision = snapRev

                if (translated.isBlank()) continue
                if (latestState.utteranceId == snapUtt &&
                    !latestState.isTranslationFinal &&
                    latestState.fullEnglishText.isNotBlank()
                ) {
                    latestState = latestState.copy(vietnameseDraft = translated)
                    pushToUiIfNotFrozen()
                }
            }
        }
    }
}
