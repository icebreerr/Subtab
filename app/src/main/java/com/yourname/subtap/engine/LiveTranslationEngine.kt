package com.yourname.subtap.engine

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface ModelStatus {
    data object Idle : ModelStatus
    data object Downloading : ModelStatus
    data object Ready : ModelStatus
    data class Error(val message: String) : ModelStatus
}

/** Lưu cấu hình chế độ dịch mượt AI và tùy chọn hiển thị phụ đề Live trên máy. */
object TranslationConfigHub {
    private const val PREFS_NAME = "subtap_translation_prefs"
    private const val KEY_USE_AI = "use_ai_smooth"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_SHOW_PREV_VI = "show_prev_vi_translation"

    @Volatile
    private var initialized = false

    private val _useAiSmooth = MutableStateFlow(false)
    val useAiSmooth: StateFlow<Boolean> = _useAiSmooth.asStateFlow()

    private val _apiKey = MutableStateFlow("")
    val apiKey: StateFlow<String> = _apiKey.asStateFlow()

    private val _showPrevViTranslation = MutableStateFlow(true)
    val showPrevViTranslation: StateFlow<Boolean> = _showPrevViTranslation.asStateFlow()

    private val _lastAiError = MutableStateFlow<String?>(null)
    val lastAiError: StateFlow<String?> = _lastAiError.asStateFlow()

    private val _configVersion = MutableStateFlow(0L)
    val configVersion: StateFlow<Long> = _configVersion.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _useAiSmooth.value = prefs.getBoolean(KEY_USE_AI, false)
        _apiKey.value = prefs.getString(KEY_GEMINI_API_KEY, "").orEmpty().trim()
        _showPrevViTranslation.value = prefs.getBoolean(KEY_SHOW_PREV_VI, true)
        initialized = true
    }

    fun setUseAiSmooth(context: Context, enabled: Boolean) {
        init(context)
        _useAiSmooth.value = enabled
        _lastAiError.value = null
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_USE_AI, enabled)
            .apply()
        _configVersion.value = _configVersion.value + 1
    }

    fun setApiKey(context: Context, rawKey: String) {
        init(context)
        val clean = rawKey.trim()
        _apiKey.value = clean
        _lastAiError.value = null
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GEMINI_API_KEY, clean)
            .apply()
        _configVersion.value = _configVersion.value + 1
    }

    fun setShowPrevViTranslation(context: Context, show: Boolean) {
        init(context)
        _showPrevViTranslation.value = show
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHOW_PREV_VI, show)
            .apply()
    }

    internal fun reportAiError(message: String?) {
        _lastAiError.value = message
    }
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

/**
 * Bộ dịch 2 chiều Anh <-> Việt:
 * - Mặc định chạy hoàn toàn offline bằng Google ML Kit (có tiền xử lý khẩu ngữ Việt).
 * - Tùy chọn bật Dịch mượt AI (Gemini API) cho câu khẩu ngữ Zalo/Facebook tự nhiên như người bản xứ,
 *   tự động rơi về offline nếu mất mạng hoặc chưa có API key.
 */
class OfflineEnViTranslator {
    private val enToViTranslator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.VIETNAMESE)
            .build()
    )

    private val viToEnTranslator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.VIETNAMESE)
            .setTargetLanguage(TranslateLanguage.ENGLISH)
            .build()
    )

    private var isClosed = false

    private val _modelStatus = MutableStateFlow<ModelStatus>(ModelStatus.Idle)
    val modelStatus: StateFlow<ModelStatus> = _modelStatus.asStateFlow()

    suspend fun ensureModelDownloaded() {
        if (isClosed || _modelStatus.value is ModelStatus.Downloading) return
        if (_modelStatus.value is ModelStatus.Ready) return
        _modelStatus.value = ModelStatus.Downloading
        try {
            val conditions = DownloadConditions.Builder().build()
            enToViTranslator.downloadModelIfNeeded(conditions).awaitVoid()
            viToEnTranslator.downloadModelIfNeeded(conditions).awaitVoid()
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

    /** Dịch offline Anh -> Việt (giữ tốc độ tức thì cho phụ đề livestream). */
    suspend fun translate(text: String): String {
        val cleaned = text.trim()
        if (isClosed || cleaned.isEmpty() || _modelStatus.value !is ModelStatus.Ready) {
            return ""
        }
        val direct = try {
            enToViTranslator.translate(cleaned).awaitString().trim()
        } catch (_: Exception) {
            ""
        }
        if (direct.isNotEmpty() && !direct.equals(cleaned, ignoreCase = true)) {
            return direct
        }

        if (!cleaned.contains(' ')) {
            val lower = cleaned.lowercase()
            val candidates = buildList {
                if (lower.endsWith("tly") && lower.length > 5) add(lower.dropLast(2) + "ally")
                if (lower.endsWith("icly") && lower.length > 5) add(lower.dropLast(2) + "ally")
                if (lower.endsWith("ly") && lower.length > 5 && !lower.endsWith("ally")) {
                    add(lower.dropLast(2) + "ally")
                }
                if (lower.endsWith("ing") && lower.length > 4) {
                    add(lower.removeSuffix("ing"))
                    add(lower.removeSuffix("ing") + "e")
                }
                if (lower.endsWith("ed") && lower.length > 3) {
                    add(lower.removeSuffix("ed"))
                    add(lower.removeSuffix("ed") + "e")
                }
                if (lower.endsWith("s") && lower.length > 3) add(lower.removeSuffix("s"))
            }.distinct()

            for (cand in candidates) {
                val alt = try {
                    enToViTranslator.translate(cand).awaitString().trim()
                } catch (_: Exception) {
                    ""
                }
                if (alt.isNotEmpty() &&
                    !alt.equals(cand, ignoreCase = true) &&
                    !alt.equals(cleaned, ignoreCase = true)
                ) {
                    return alt
                }
            }
        }

        return direct
    }

    /** Dịch offline Việt -> Anh kèm chuẩn hóa nhẹ khẩu ngữ & viết tắt phổ biến. */
    suspend fun translateViToEn(text: String): String {
        val cleaned = text.trim()
        if (isClosed || cleaned.isEmpty() || _modelStatus.value !is ModelStatus.Ready) {
            return ""
        }
        val normalized = normalizeColloquialVietnameseForMt(cleaned)
        return try {
            viToEnTranslator.translate(normalized).awaitString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Dịch thông minh cho màn hình song ngữ:
     * - Nếu người dùng bật Dịch mượt AI + đã nhập Gemini API Key -> dịch mượt tự nhiên.
     * - Nếu tắt, không có key hoặc mất mạng -> tự động rơi về ML Kit offline.
     */
    suspend fun translateSmart(text: String, isViToEn: Boolean): Pair<String, Boolean> {
        val cleaned = text.trim()
        if (isClosed || cleaned.isEmpty()) return "" to false

        val useAi = TranslationConfigHub.useAiSmooth.value
        val key = TranslationConfigHub.apiKey.value
        if (useAi && key.isNotBlank()) {
            val aiResult = callGeminiSmoothTranslate(cleaned, isViToEn, key)
            if (!aiResult.isNullOrBlank()) {
                TranslationConfigHub.reportAiError(null)
                return aiResult to true
            }
        }

        val offline = if (isViToEn) translateViToEn(cleaned) else translate(cleaned)
        return offline to false
    }

    private suspend fun callGeminiSmoothTranslate(
        text: String,
        isViToEn: Boolean,
        apiKey: String
    ): String? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val endpoint =
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-lite:generateContent?key=$apiKey"
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 7000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            val prompt = if (isViToEn) {
                "Translate this casual Vietnamese chat message into natural, idiomatic everyday English. " +
                    "Understand Vietnamese slang, abbreviations, and mild OCR typos. " +
                    "Reply with ONLY the English translation, no quotes or explanation:\n$text"
            } else {
                "Dịch câu/bình luận tiếng Anh sau sang tiếng Việt tự nhiên, mềm mại đúng văn phong giao tiếp mạng xã hội. " +
                    "Chỉ trả về đúng bản dịch tiếng Việt, không giải thích hay thêm ngoặc kép:\n$text"
            }

            val body = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", prompt))
                        )
                    )
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.2)
                        put("maxOutputTokens", 180)
                    }
                )
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
                writer.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                TranslationConfigHub.reportAiError("AI tạm không phản hồi (HTTP $code) — đang dùng dịch offline")
                return@withContext null
            }

            val respText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(respText)
            val candidates = json.optJSONArray("candidates") ?: return@withContext null
            val first = candidates.optJSONObject(0) ?: return@withContext null
            val content = first.optJSONObject("content") ?: return@withContext null
            val parts = content.optJSONArray("parts") ?: return@withContext null
            val out = parts.optJSONObject(0)?.optString("text", "")?.trim()
                ?.removeSurrounding("\"")
                ?.trim()
            if (out.isNullOrBlank()) null else out
        } catch (_: Exception) {
            TranslationConfigHub.reportAiError("Không kết nối được AI — đang dùng dịch offline")
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        runCatching { enToViTranslator.close() }
        runCatching { viToEnTranslator.close() }
    }

    companion object {
        private val VI_SLANG_RULES: List<Pair<Regex, String>> = listOf(
            Regex("\\b(tý|tí)\\s+về\\b", RegexOption.IGNORE_CASE) to "lát nữa về",
            Regex("\\b(tý|tí)\\s+nữa\\b", RegexOption.IGNORE_CASE) to "lát nữa",
            Regex("^\\s*(tý|tí)\\b", RegexOption.IGNORE_CASE) to "Lát nữa",
            Regex("\\bvất\\s+cho\\b", RegexOption.IGNORE_CASE) to "đưa cho",
            Regex("\\bvứt\\s+cho\\b", RegexOption.IGNORE_CASE) to "đưa cho",
            Regex("\\b(ko|k|kh)\\b", RegexOption.IGNORE_CASE) to "không",
            Regex("\\b(đc|dc)\\b", RegexOption.IGNORE_CASE) to "được",
            Regex("\\b(e)\\b", RegexOption.IGNORE_CASE) to "em",
            Regex("\\b(mng|mn)\\b", RegexOption.IGNORE_CASE) to "mọi người",
            Regex("\\b(cx)\\b", RegexOption.IGNORE_CASE) to "cũng",
            Regex("\\b(vs)\\b", RegexOption.IGNORE_CASE) to "với",
            Regex("\\b(đg|dg)\\b", RegexOption.IGNORE_CASE) to "đang",
            Regex("\\b(ntn)\\b", RegexOption.IGNORE_CASE) to "như thế nào",
            Regex("\\b(bt)\\b", RegexOption.IGNORE_CASE) to "bình thường",
            Regex("\\bquyển\\s+lich\\b", RegexOption.IGNORE_CASE) to "quyển lịch"
        )

        fun normalizeColloquialVietnameseForMt(input: String): String {
            var out = input
            for ((regex, replacement) in VI_SLANG_RULES) {
                out = regex.replace(out, replacement)
            }
            return out.replace(Regex("\\s+"), " ").trim()
        }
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
    val isManuallyPaused: Boolean = false,
    val liveTickerStableEnglish: String = "",
    val liveTickerTailEnglish: String = "",
    val liveTickerVietnamese: String = ""
) {
    val fullEnglishText: String
        get() = listOf(stableEnglish, liveTailEnglish)
            .filter { it.isNotBlank() }
            .joinToString(" ")

    val isEffectivelyFrozen: Boolean
        get() = isFrozenForLookup || isManuallyPaused
}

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

        pushToUi()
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
        pushToUi()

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
            pushToUi()
        }
    }

    fun freezeForWordLookup() {
        _uiState.update {
            it.copy(
                isFrozenForLookup = true,
                liveTickerStableEnglish = latestState.stableEnglish,
                liveTickerTailEnglish = latestState.liveTailEnglish,
                liveTickerVietnamese = latestState.vietnameseDraft
            )
        }
    }

    fun resumeLive() {
        val manualPaused = _uiState.value.isManuallyPaused
        if (manualPaused) {
            _uiState.update { it.copy(isFrozenForLookup = false) }
        } else {
            _uiState.value = latestState.copy(
                isFrozenForLookup = false,
                isManuallyPaused = false,
                liveTickerStableEnglish = latestState.stableEnglish,
                liveTickerTailEnglish = latestState.liveTailEnglish,
                liveTickerVietnamese = latestState.vietnameseDraft
            )
        }
    }

    fun setManualPaused(paused: Boolean) {
        if (paused) {
            _uiState.update {
                it.copy(
                    isManuallyPaused = true,
                    liveTickerStableEnglish = latestState.stableEnglish,
                    liveTickerTailEnglish = latestState.liveTailEnglish,
                    liveTickerVietnamese = latestState.vietnameseDraft
                )
            }
        } else {
            val lookupFrozen = _uiState.value.isFrozenForLookup
            if (lookupFrozen) {
                _uiState.update { it.copy(isManuallyPaused = false) }
            } else {
                _uiState.value = latestState.copy(
                    isFrozenForLookup = false,
                    isManuallyPaused = false,
                    liveTickerStableEnglish = latestState.stableEnglish,
                    liveTickerTailEnglish = latestState.liveTailEnglish,
                    liveTickerVietnamese = latestState.vietnameseDraft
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

    private fun pushToUi() {
        val cur = _uiState.value
        if (!cur.isFrozenForLookup && !cur.isManuallyPaused) {
            _uiState.value = latestState.copy(
                isFrozenForLookup = false,
                isManuallyPaused = false,
                liveTickerStableEnglish = latestState.stableEnglish,
                liveTickerTailEnglish = latestState.liveTailEnglish,
                liveTickerVietnamese = latestState.vietnameseDraft
            )
        } else {
            // Đang giữ câu để tra từ / tạm dừng:
            // Giữ nguyên toàn bộ câu bị đóng băng bên dưới, chỉ cập nhật dòng Live thời gian thực phía trên cùng.
            _uiState.value = cur.copy(
                liveTickerStableEnglish = latestState.stableEnglish,
                liveTickerTailEnglish = latestState.liveTailEnglish,
                liveTickerVietnamese = latestState.vietnameseDraft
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
                    pushToUi()
                }
            }
        }
    }
}
