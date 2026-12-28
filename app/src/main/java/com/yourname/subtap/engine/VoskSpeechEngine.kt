package com.yourname.subtap.engine

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

sealed interface SpeechEvent {
    data class Partial(val text: String) : SpeechEvent
    data class Final(val text: String) : SpeechEvent
}

sealed interface VoskModelState {
    data object NotInstalled : VoskModelState
    data class Downloading(val progressPercent: Int?, val label: String) : VoskModelState
    data object Extracting : VoskModelState
    data class Ready(val modelPath: String) : VoskModelState
    data class Error(val message: String) : VoskModelState
}

/**
 * Quản lý tải, giải nén an toàn, nhập file ZIP và xóa mô hình Vosk EN nhỏ (~40 MB).
 */
object VoskModelManager {
    private const val MODEL_FOLDER_NAME = "vosk-en"
    private const val MODEL_DOWNLOAD_URL =
        "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    private const val MAX_REDIRECTS = 5

    private val _state = MutableStateFlow<VoskModelState>(VoskModelState.NotInstalled)
    val state: StateFlow<VoskModelState> = _state.asStateFlow()

    @Volatile
    private var isBusy = false

    private fun modelsBaseDir(context: Context): File = File(context.filesDir, "models")

    private fun modelStorageDir(context: Context): File =
        File(modelsBaseDir(context), MODEL_FOLDER_NAME)

    /** Tìm thư mục gốc hợp lệ của mô hình Vosk (chứa am/final.mdl và conf/mfcc.conf). */
    private fun findValidModelRoot(dir: File, maxDepth: Int = 3): File? {
        if (!dir.exists() || !dir.isDirectory) return null
        val hasAcoustic = File(dir, "am/final.mdl").exists()
        val hasConfig = File(dir, "conf/mfcc.conf").exists()
        if (hasAcoustic && hasConfig) return dir
        if (maxDepth <= 0) return null
        val children = dir.listFiles() ?: return null
        for (child in children) {
            if (child.isDirectory) {
                val found = findValidModelRoot(child, maxDepth - 1)
                if (found != null) return found
            }
        }
        return null
    }

    fun resolveModelDir(context: Context): File? =
        findValidModelRoot(modelStorageDir(context))

    fun refreshStatus(context: Context) {
        if (isBusy) return
        val existing = resolveModelDir(context)
        _state.value = if (existing != null) {
            VoskModelState.Ready(existing.absolutePath)
        } else {
            VoskModelState.NotInstalled
        }
    }

    suspend fun downloadAndInstall(context: Context) = withContext(Dispatchers.IO) {
        if (isBusy) return@withContext
        isBusy = true
        val appContext = context.applicationContext
        val tempZip = File(appContext.cacheDir, "vosk_en_download.zip.part")
        try {
            _state.value = VoskModelState.Downloading(0, "Đang kết nối máy chủ mô hình...")
            downloadWithRedirects(MODEL_DOWNLOAD_URL, tempZip) { downloaded, total ->
                if (total > 0L) {
                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    val mbDone = downloaded / (1024f * 1024f)
                    val mbTotal = total / (1024f * 1024f)
                    _state.value = VoskModelState.Downloading(
                        progressPercent = pct,
                        label = "Đang tải mô hình Vosk EN: $pct% (%.1f / %.1f MB)".format(mbDone, mbTotal)
                    )
                } else {
                    val mbDone = downloaded / (1024f * 1024f)
                    _state.value = VoskModelState.Downloading(
                        progressPercent = null,
                        label = "Đang tải mô hình Vosk EN: %.1f MB...".format(mbDone)
                    )
                }
            }

            tempZip.inputStream().use { stream ->
                installFromZipStream(appContext, stream)
            }
        } catch (e: Exception) {
            _state.value = VoskModelState.Error(
                e.localizedMessage ?: "Không tải hoặc giải nén được mô hình Vosk."
            )
        } finally {
            runCatching { tempZip.delete() }
            isBusy = false
        }
    }

    suspend fun importFromUri(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        if (isBusy) return@withContext
        isBusy = true
        val appContext = context.applicationContext
        try {
            _state.value = VoskModelState.Extracting
            val stream = appContext.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Không mở được file ZIP đã chọn.")
            stream.use { installFromZipStream(appContext, it) }
        } catch (e: Exception) {
            _state.value = VoskModelState.Error(
                e.localizedMessage ?: "File ZIP không phải mô hình Vosk hợp lệ."
            )
        } finally {
            isBusy = false
        }
    }

    suspend fun deleteModel(context: Context) = withContext(Dispatchers.IO) {
        if (isBusy) return@withContext
        runCatching { modelStorageDir(context.applicationContext).deleteRecursively() }
        _state.value = VoskModelState.NotInstalled
    }

    private fun downloadWithRedirects(
        startUrl: String,
        targetFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ) {
        var currentUrl = startUrl
        var redirects = 0
        var connection: HttpURLConnection? = null

        try {
            while (true) {
                val url = URL(currentUrl)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "SubTap-Android")
                }
                connection = conn
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IllegalStateException("Máy chủ chuyển hướng nhưng thiếu địa chỉ.")
                    conn.disconnect()
                    connection = null
                    redirects++
                    if (redirects > MAX_REDIRECTS) {
                        throw IllegalStateException("Quá nhiều lần chuyển hướng khi tải mô hình.")
                    }
                    currentUrl = URL(url, location).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("Máy chủ trả về mã lỗi HTTP $code.")
                }

                val totalBytes = conn.contentLengthLong
                targetFile.parentFile?.mkdirs()
                if (targetFile.exists()) targetFile.delete()

                var downloaded = 0L
                var lastReportMs = 0L
                BufferedInputStream(conn.inputStream).use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 150L) {
                                lastReportMs = now
                                onProgress(downloaded, totalBytes)
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(downloaded, totalBytes)
                break
            }
        } finally {
            connection?.disconnect()
        }
    }

    private fun installFromZipStream(context: Context, inputStream: InputStream) {
        _state.value = VoskModelState.Extracting
        val baseDir = modelsBaseDir(context)
        baseDir.mkdirs()

        val stagingDir = File(baseDir, "${MODEL_FOLDER_NAME}_staging")
        val targetDir = modelStorageDir(context)
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        try {
            val canonicalRoot = stagingDir.canonicalPath + File.separator
            var extractedFiles = 0

            ZipInputStream(BufferedInputStream(inputStream)).use { zip ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val outFile = File(stagingDir, entry.name)
                    val outCanonical = outFile.canonicalPath
                    if (!outCanonical.startsWith(canonicalRoot) &&
                        outCanonical != stagingDir.canonicalPath
                    ) {
                        throw SecurityException("Phát hiện đường dẫn không an toàn trong file ZIP.")
                    }

                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val read = zip.read(buffer)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                            }
                        }
                        extractedFiles++
                    }
                    zip.closeEntry()
                }
            }

            if (extractedFiles == 0) {
                throw IllegalStateException("File ZIP trống hoặc không giải nén được dữ liệu.")
            }

            val validRoot = findValidModelRoot(stagingDir)
                ?: throw IllegalStateException(
                    "Không thấy dữ liệu mô hình Vosk hợp lệ (thiếu am/final.mdl hoặc conf/mfcc.conf)."
                )

            // Đưa mô hình vừa giải nén hợp lệ vào thư mục chính
            val backupDir = File(baseDir, "${MODEL_FOLDER_NAME}_old")
            if (backupDir.exists()) backupDir.deleteRecursively()
            if (targetDir.exists()) {
                if (!targetDir.renameTo(backupDir)) {
                    targetDir.deleteRecursively()
                }
            }

            val moved = stagingDir.renameTo(targetDir)
            if (!moved) {
                targetDir.mkdirs()
                validRoot.copyRecursively(targetDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            if (backupDir.exists()) backupDir.deleteRecursively()

            val finalRoot = findValidModelRoot(targetDir)
                ?: throw IllegalStateException("Lỗi xác minh mô hình sau khi cài đặt.")
            _state.value = VoskModelState.Ready(finalRoot.absolutePath)
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            throw e
        }
    }
}

/**
 * Bộ nhận diện giọng nói streaming dùng Vosk (chuẩn đầu vào PCM 16 kHz, 16-bit mono little-endian).
 */
class VoskStreamRecognizer(modelDir: File) {
    private val model = Model(modelDir.absolutePath)
    private val recognizer = Recognizer(model, 16000.0f)

    private var lastPartial = ""
    private var isClosed = false

    private val whitespaceRegex = Regex("\\s+")

    fun processPcm16k(pcmBytes: ByteArray, onEvent: (SpeechEvent) -> Unit) {
        if (isClosed || pcmBytes.isEmpty()) return

        val isEndpoint = recognizer.acceptWaveForm(pcmBytes, pcmBytes.size)
        if (isEndpoint) {
            val finalText = extractJsonField(recognizer.result, "text")
            lastPartial = ""
            if (finalText.isNotEmpty()) {
                onEvent(SpeechEvent.Final(finalText))
            }
        } else {
            val partial = extractJsonField(recognizer.partialResult, "partial")
            if (partial.isNotEmpty() && partial != lastPartial) {
                val wordCount = partial.split(whitespaceRegex).size
                if (wordCount >= MAX_PARTIAL_WORDS) {
                    // Tự chốt đoạn khi người nói liên thanh quá dài để phụ đề gọn dễ đọc
                    val flushed = extractJsonField(recognizer.finalResult, "text")
                    lastPartial = ""
                    val textToEmit = if (flushed.isNotEmpty()) flushed else partial
                    onEvent(SpeechEvent.Final(textToEmit))
                } else {
                    lastPartial = partial
                    onEvent(SpeechEvent.Partial(partial))
                }
            }
        }
    }

    /** Chốt nốt những từ cuối cùng khi bấm Dừng để không mất lời nói. */
    fun flush(onEvent: (SpeechEvent) -> Unit) {
        if (isClosed) return
        val finalText = extractJsonField(recognizer.finalResult, "text")
        lastPartial = ""
        if (finalText.isNotEmpty()) {
            onEvent(SpeechEvent.Final(finalText))
        }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        runCatching { recognizer.close() }
        runCatching { model.close() }
    }

    private fun extractJsonField(rawJson: String?, field: String): String {
        if (rawJson.isNullOrBlank()) return ""
        return runCatching {
            JSONObject(rawJson).optString(field, "").trim()
        }.getOrDefault("")
    }

    companion object {
        private const val MAX_PARTIAL_WORDS = 24
    }
}
