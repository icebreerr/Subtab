package com.yourname.subtap.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.random.Random

data class SavedVocabItem(
    val id: String,
    val word: String,
    val ipa: String = "",
    val partOfSpeech: String = "",
    val meaning: String,
    val exampleSentence: String = "",
    val savedAt: Long = System.currentTimeMillis()
)

/**
 * Kho lưu trữ sổ từ vựng offline (JSON nội bộ) và cấu hình Flashcard màn hình khóa.
 */
object VocabRepository {
    private const val FILE_NAME = "subtap_vocab_notebook.json"
    private const val PREFS_NAME = "subtap_flashcard_prefs"
    private const val KEY_INTERVAL_MINUTES = "flashcard_interval_minutes"

    private val lock = Any()
    @Volatile
    private var initialized = false

    private val _items = MutableStateFlow<List<SavedVocabItem>>(emptyList())
    val items: StateFlow<List<SavedVocabItem>> = _items.asStateFlow()

    private val _intervalMinutes = MutableStateFlow(3)
    val intervalMinutes: StateFlow<Int> = _intervalMinutes.asStateFlow()

    private val _isFlashcardRunning = MutableStateFlow(false)
    val isFlashcardRunning: StateFlow<Boolean> = _isFlashcardRunning.asStateFlow()

    private val _currentFlashcard = MutableStateFlow<SavedVocabItem?>(null)
    val currentFlashcard: StateFlow<SavedVocabItem?> = _currentFlashcard.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            _intervalMinutes.value = prefs.getInt(KEY_INTERVAL_MINUTES, 3).coerceIn(1, 240)
            _items.value = loadFromDisk(appCtx)
            initialized = true
        }
    }

    fun normalizeId(wordOrKey: String): String =
        SharedWordDictionary.cleanLookupKey(wordOrKey).ifBlank {
            wordOrKey.trim().lowercase()
        }

    fun isSaved(wordOrKey: String): Boolean {
        val id = normalizeId(wordOrKey)
        if (id.isEmpty()) return false
        return _items.value.any { it.id == id }
    }

    /** Nếu từ chưa có thì lưu, nếu đã có thì bỏ lưu. Trả về true nếu trạng thái mới là đã lưu. */
    fun toggleSave(context: Context, item: SavedVocabItem): Boolean {
        init(context)
        val cleanId = normalizeId(item.id.ifBlank { item.word })
        if (cleanId.isEmpty()) return false
        synchronized(lock) {
            val current = _items.value.toMutableList()
            val existingIdx = current.indexOfFirst { it.id == cleanId }
            val nowSaved = if (existingIdx >= 0) {
                current.removeAt(existingIdx)
                false
            } else {
                current.add(0, item.copy(id = cleanId, savedAt = System.currentTimeMillis()))
                true
            }
            _items.value = current
            saveToDisk(context.applicationContext, current)
            return nowSaved
        }
    }

    fun addOrUpdate(context: Context, item: SavedVocabItem) {
        init(context)
        val cleanId = normalizeId(item.id.ifBlank { item.word })
        if (cleanId.isEmpty()) return
        synchronized(lock) {
            val current = _items.value.toMutableList()
            current.removeAll { it.id == cleanId }
            current.add(0, item.copy(id = cleanId, savedAt = System.currentTimeMillis()))
            _items.value = current
            saveToDisk(context.applicationContext, current)
        }
    }

    fun remove(context: Context, id: String) {
        init(context)
        synchronized(lock) {
            val current = _items.value.filterNot { it.id == id }
            _items.value = current
            saveToDisk(context.applicationContext, current)
        }
    }

    fun setIntervalMinutes(context: Context, minutes: Int) {
        init(context)
        val clamped = minutes.coerceIn(1, 240)
        _intervalMinutes.value = clamped
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_INTERVAL_MINUTES, clamped)
            .apply()
    }

    fun setFlashcardRunning(running: Boolean) {
        _isFlashcardRunning.value = running
        if (!running) {
            _currentFlashcard.value = null
        }
    }

    fun setCurrentFlashcard(item: SavedVocabItem?) {
        _currentFlashcard.value = item
    }

    fun pickRandomNext(excludeId: String?): SavedVocabItem? {
        val list = _items.value
        if (list.isEmpty()) return null
        if (list.size == 1) return list.first()
        val candidates = if (excludeId != null) list.filterNot { it.id == excludeId } else list
        val pool = if (candidates.isNotEmpty()) candidates else list
        return pool[Random.nextInt(pool.size)]
    }

    /** Nạp vài từ thông dụng để người dùng có thể thử Flashcard màn hình khóa ngay. */
    fun seedStarterWords(context: Context) {
        init(context)
        val starters = listOf(
            SavedVocabItem(
                id = "appreciate",
                word = "appreciate",
                ipa = "/əˈpriːʃieɪt/",
                partOfSpeech = "v.",
                meaning = "trân trọng, cảm kích",
                exampleSentence = "I really appreciate you joining tonight."
            ),
            SavedVocabItem(
                id = "actually",
                word = "actually",
                ipa = "/ˈæktʃuəli/",
                partOfSpeech = "adv.",
                meaning = "thực ra, thực tế là",
                exampleSentence = "Actually, my headphones are working smoothly."
            ),
            SavedVocabItem(
                id = "smoothly",
                word = "smoothly",
                ipa = "/ˈsmuːðli/",
                partOfSpeech = "adv.",
                meaning = "một cách mượt mà, trơn tru",
                exampleSentence = "Everything is running really smoothly."
            ),
            SavedVocabItem(
                id = "pronunciation",
                word = "pronunciation",
                ipa = "/prəˌnʌnsiˈeɪʃn/",
                partOfSpeech = "n.",
                meaning = "cách phát âm",
                exampleSentence = "Practice English pronunciation together."
            ),
            SavedVocabItem(
                id = "believe",
                word = "believe",
                ipa = "/bɪˈliːv/",
                partOfSpeech = "v.",
                meaning = "tin tưởng, cho rằng",
                exampleSentence = "I can't believe it's already working!"
            ),
            SavedVocabItem(
                id = "quiet",
                word = "quiet",
                ipa = "/ˈkwaɪət/",
                partOfSpeech = "adj.",
                meaning = "im lặng, yên tĩnh",
                exampleSentence = "Everyone is quiet right now."
            )
        )
        synchronized(lock) {
            val current = _items.value.toMutableList()
            val existingIds = current.map { it.id }.toSet()
            starters.forEach { starter ->
                if (starter.id !in existingIds) {
                    current.add(starter)
                }
            }
            _items.value = current
            saveToDisk(context.applicationContext, current)
        }
    }

    private fun loadFromDisk(appCtx: Context): List<SavedVocabItem> {
        val file = File(appCtx.filesDir, FILE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
            val raw = file.readText()
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val word = obj.optString("word", "").trim()
                    val meaning = obj.optString("meaning", "").trim()
                    if (word.isEmpty() || meaning.isEmpty()) continue
                    val id = obj.optString("id", "").ifBlank { normalizeId(word) }
                    add(
                        SavedVocabItem(
                            id = id,
                            word = word,
                            ipa = obj.optString("ipa", ""),
                            partOfSpeech = obj.optString("partOfSpeech", ""),
                            meaning = meaning,
                            exampleSentence = obj.optString("exampleSentence", ""),
                            savedAt = obj.optLong("savedAt", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveToDisk(appCtx: Context, items: List<SavedVocabItem>) {
        runCatching {
            val arr = JSONArray()
            items.forEach { item ->
                val obj = JSONObject().apply {
                    put("id", item.id)
                    put("word", item.word)
                    put("ipa", item.ipa)
                    put("partOfSpeech", item.partOfSpeech)
                    put("meaning", item.meaning)
                    put("exampleSentence", item.exampleSentence)
                    put("savedAt", item.savedAt)
                }
                arr.put(obj)
            }
            val target = File(appCtx.filesDir, FILE_NAME)
            val temp = File(appCtx.filesDir, "$FILE_NAME.tmp")
            temp.writeText(arr.toString())
            if (!temp.renameTo(target)) {
                target.writeText(arr.toString())
                temp.delete()
            }
        }
    }
}
