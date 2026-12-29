package com.yourname.subtap.overlay

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.yourname.subtap.data.SavedVocabItem
import com.yourname.subtap.data.SharedWordDictionary
import com.yourname.subtap.data.VocabRepository
import com.yourname.subtap.engine.ModelStatus
import com.yourname.subtap.engine.OfflineEnViTranslator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private data class OcrHitResult(
    val word: String,
    val lineText: String,
    val blockText: String
)

private suspend fun Task<Text>.awaitText(): Text = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { e ->
        if (cont.isActive) cont.resumeWithException(e)
    }
    addOnCanceledListener {
        if (cont.isActive) cont.cancel()
    }
}

/** Cầu nối điều khiển giữa giao diện SubTap chính và dịch vụ Kính lúp chạm dịch màn hình. */
object ScreenTapTranslateHub {
    private const val PREFS_NAME = "subtap_screen_tap_prefs"
    private const val KEY_BUBBLE_ENABLED = "bubble_enabled"

    private var serviceRef = WeakReference<ScreenTapTranslateService>(null)

    private val _isServiceConnected = MutableStateFlow(false)
    val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

    private val _isBubbleEnabled = MutableStateFlow(true)
    val isBubbleEnabled: StateFlow<Boolean> = _isBubbleEnabled.asStateFlow()

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _isBubbleEnabled.value = prefs.getBoolean(KEY_BUBBLE_ENABLED, true)
    }

    fun isAccessibilityEnabled(context: Context): Boolean {
        if (_isServiceConnected.value) return true
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val fullName = "${context.packageName}/${ScreenTapTranslateService::class.java.name}"
        val shortName = "${context.packageName}/.overlay.ScreenTapTranslateService"
        return enabledServices.split(':').any { entry ->
            entry.equals(fullName, ignoreCase = true) || entry.equals(shortName, ignoreCase = true)
        }
    }

    fun setBubbleEnabled(context: Context, enabled: Boolean) {
        _isBubbleEnabled.value = enabled
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BUBBLE_ENABLED, enabled)
            .apply()
        serviceRef.get()?.applyBubblePreference(enabled)
    }

    internal fun onServiceConnected(service: ScreenTapTranslateService) {
        serviceRef = WeakReference(service)
        _isServiceConnected.value = true
    }

    internal fun onServiceDisconnected(service: ScreenTapTranslateService) {
        if (serviceRef.get() === service) {
            serviceRef = WeakReference(null)
            _isServiceConnected.value = false
        }
    }
}

/**
 * Dịch vụ Trợ năng cung cấp nút Kính lúp nổi (🔍) cho toàn hệ thống (TikTok, Facebook, Zalo...):
 * - Chạm từ tiếng Anh -> tự động dịch đúng từ đó sang tiếng Việt (kèm nghe & lưu sổ từ).
 * - Chạm câu tiếng Việt -> tự động dịch cả câu sang tiếng Anh (kèm nghe & sao chép).
 */
class ScreenTapTranslateService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private lateinit var translator: OfflineEnViTranslator
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var touchSlop = 16

    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var isBubbleAttached = false
    private var parkedX = 0
    private var parkedY = 0

    private var pickerOverlay: FrameLayout? = null
    private var isPickerAttached = false

    private var resultCard: LinearLayout? = null
    private var resultParams: WindowManager.LayoutParams? = null
    private var isResultAttached = false

    private var resultBadgeView: TextView? = null
    private var resultHeaderTextView: TextView? = null
    private var resultSubMetaView: TextView? = null
    private var resultOriginalBox: TextView? = null
    private var resultMainMeaningView: TextView? = null
    private var resultSpeakBtn: TextView? = null
    private var resultSaveBtn: TextView? = null
    private var resultCopyBtn: TextView? = null
    private var resultAltModeBtn: TextView? = null

    private var lookupSeq = 0L
    private var currentSpeakText = ""
    private var currentCopyText = ""
    private var currentSaveCandidate: SavedVocabItem? = null
    private var currentAltFullEnSentence = ""

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Không xử lý sự kiện liên tục để tiết kiệm pin; chỉ đọc nội dung đúng lúc người dùng chạm.
    }

    override fun onInterrupt() = Unit

    override fun onServiceConnected() {
        super.onServiceConnected()
        VocabRepository.init(applicationContext)
        ScreenTapTranslateHub.init(applicationContext)

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        translator = OfflineEnViTranslator()
        scope.launch { translator.ensureModelDownloaded() }

        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.US)
                isTtsReady = res != TextToSpeech.LANG_MISSING_DATA &&
                    res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }

        buildBubbleView()
        buildPickerOverlay()
        buildResultCard()

        ScreenTapTranslateHub.onServiceConnected(this)
        applyBubblePreference(ScreenTapTranslateHub.isBubbleEnabled.value)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupAll()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupAll()
        super.onDestroy()
    }

    fun applyBubblePreference(enabled: Boolean) {
        mainHandler.post {
            if (enabled) {
                showBubble()
            } else {
                hidePicker()
                hideResultCard()
                hideBubble()
            }
        }
    }

    private fun cleanupAll() {
        ScreenTapTranslateHub.onServiceDisconnected(this)
        hidePicker()
        hideResultCard()
        hideBubble()
        scope.cancel()
        runCatching { textRecognizer.close() }
        if (::translator.isInitialized) {
            translator.close()
        }
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        isTtsReady = false
    }

    // ==================== 1. NÚT KÍNH LÚP NỔI (🔍) ====================

    @SuppressLint("ClickableViewAccessibility")
    private fun buildBubbleView() {
        val (screenW, screenH) = screenSize()
        val sizePx = dp(46)
        parkedX = screenW - sizePx - dp(10)
        parkedY = (screenH * 0.45f).roundToInt()

        val bubble = TextView(this).apply {
            text = "🔍"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTextColor(Color.WHITE)
            background = circleDrawable(
                fillColor = Color.argb(232, 22, 27, 38),
                strokeColor = Color.parseColor("#FFE066"),
                strokeWidthDp = 2
            )
            elevation = dpF(6f)
        }

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = parkedX
            y = parkedY
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var isAiming = false

        bubble.setOnTouchListener { _, event ->
            val curParams = bubbleParams ?: return@setOnTouchListener false
            val (w, h) = screenSize()
            val edgeMargin = dp(46)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = curParams.x
                    startY = curParams.y
                    moved = false
                    isAiming = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        moved = true
                    }
                    if (moved) {
                        val newX = (startX + dx.roundToInt()).coerceIn(0, (w - sizePx).coerceAtLeast(0))
                        val newY = (startY + dy.roundToInt()).coerceIn(safeTopY(), (h - sizePx - dp(16)).coerceAtLeast(safeTopY()))
                        curParams.x = newX
                        curParams.y = newY
                        safeUpdateView(bubble, curParams)

                        val centerX = newX + sizePx / 2
                        val nowAiming = centerX > edgeMargin && centerX < (w - edgeMargin)
                        if (nowAiming != isAiming) {
                            isAiming = nowAiming
                            updateBubbleAppearance(aiming = isAiming)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    updateBubbleAppearance(aiming = false)
                    if (!moved) {
                        // Chạm nhẹ: mở lớp chọn 1 chạm để chấm thẳng vào từ/câu
                        hideResultCard()
                        showPicker()
                    } else {
                        val centerX = curParams.x + sizePx / 2
                        val centerY = curParams.y + sizePx / 2
                        if (isAiming) {
                            // Thả kính lúp ngay trên văn bản -> quét dịch tại tâm và trượt gọn lại mép
                            snapBubbleToEdge(curParams.x, curParams.y)
                            triggerTranslateAt(centerX, centerY)
                        } else {
                            // Thả ở mép trái/phải -> chỉ di chuyển vị trí cất nút
                            snapBubbleToEdge(curParams.x, curParams.y)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = bubble
        bubbleParams = lp
    }

    private fun updateBubbleAppearance(aiming: Boolean) {
        val bubble = bubbleView ?: return
        if (aiming) {
            bubble.text = "⊕"
            bubble.setTextColor(Color.parseColor("#FFE066"))
            bubble.background = circleDrawable(
                fillColor = Color.argb(110, 255, 224, 102),
                strokeColor = Color.parseColor("#FFE066"),
                strokeWidthDp = 2
            )
        } else {
            bubble.text = "🔍"
            bubble.setTextColor(Color.WHITE)
            bubble.background = circleDrawable(
                fillColor = Color.argb(232, 22, 27, 38),
                strokeColor = Color.parseColor("#FFE066"),
                strokeWidthDp = 2
            )
        }
    }

    private fun snapBubbleToEdge(currentX: Int, currentY: Int) {
        val bubble = bubbleView ?: return
        val lp = bubbleParams ?: return
        val (w, h) = screenSize()
        val sizePx = lp.width
        val snapLeft = (currentX + sizePx / 2) < (w / 2)
        parkedX = if (snapLeft) dp(8) else (w - sizePx - dp(8)).coerceAtLeast(0)
        parkedY = currentY.coerceIn(safeTopY(), (h - sizePx - dp(24)).coerceAtLeast(safeTopY()))
        lp.x = parkedX
        lp.y = parkedY
        safeUpdateView(bubble, lp)
    }

    private fun showBubble() {
        val bubble = bubbleView ?: return
        val lp = bubbleParams ?: return
        if (isBubbleAttached) {
            bubble.visibility = View.VISIBLE
            return
        }
        val ok = runCatching { windowManager.addView(bubble, lp) }.isSuccess
        isBubbleAttached = ok
    }

    private fun hideBubble() {
        val bubble = bubbleView ?: return
        if (!isBubbleAttached) return
        runCatching { windowManager.removeView(bubble) }
        isBubbleAttached = false
    }

    // ==================== 2. CHẾ ĐỘ CHỌN 1 CHẠM ====================

    @SuppressLint("ClickableViewAccessibility")
    private fun buildPickerOverlay() {
        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(38, 10, 14, 24))
        }

        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            background = roundedBox(
                fillColor = Color.argb(238, 20, 26, 38),
                radiusDp = 22f,
                strokeColor = Color.parseColor("#FFE066")
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = safeTopY() + dp(10)
            }
        }

        val tipText = TextView(this).apply {
            text = "Chạm vào từ tiếng Anh hoặc câu tiếng Việt"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }

        val cancelBtn = TextView(this).apply {
            text = "Hủy"
            setTextColor(Color.parseColor("#FF9B9B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
            }
            setOnClickListener { hidePicker() }
        }

        banner.addView(tipText)
        banner.addView(cancelBtn)
        container.addView(banner)

        container.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val tapX = event.rawX.roundToInt()
                val tapY = event.rawY.roundToInt()
                hidePicker()
                triggerTranslateAt(tapX, tapY)
            }
            true
        }

        pickerOverlay = container
    }

    private fun showPicker() {
        val picker = pickerOverlay ?: return
        if (isPickerAttached) return
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        val ok = runCatching { windowManager.addView(picker, lp) }.isSuccess
        isPickerAttached = ok
    }

    private fun hidePicker() {
        val picker = pickerOverlay ?: return
        if (!isPickerAttached) return
        runCatching { windowManager.removeView(picker) }
        isPickerAttached = false
    }

    // ==================== 3. QUÉT CHỮ & PHÂN LUỒNG 2 CHIỀU ====================

    private fun triggerTranslateAt(tapX: Int, tapY: Int) {
        val seq = ++lookupSeq

        // Bước 1: Đọc ngay nội dung văn bản Unicode chính xác từ cây giao diện (nếu app hỗ trợ)
        val nodeText = findNodeTextAt(tapX, tapY)

        // Bước 2: Chụp màn hình + OCR cục bộ (Android 11+) để khoanh đúng từng từ tiếng Anh và đọc chữ trong ảnh
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            bubbleView?.visibility = View.INVISIBLE
            resultCard?.visibility = View.INVISIBLE

            mainHandler.postDelayed({
                if (lookupSeq != seq) {
                    restoreBubbleVisibility()
                    return@postDelayed
                }
                captureAndRecognize(tapX, tapY, seq, nodeText)
            }, 70L)
        } else {
            // Android 10 (API 29): dùng trực tiếp dữ liệu từ cây giao diện
            handleExtractionResult(
                seq = seq,
                tapY = tapY,
                nodeText = nodeText,
                ocrHit = null
            )
        }
    }

    private fun restoreBubbleVisibility() {
        if (isBubbleAttached && ScreenTapTranslateHub.isBubbleEnabled.value) {
            bubbleView?.visibility = View.VISIBLE
        }
    }

    private fun captureAndRecognize(
        tapX: Int,
        tapY: Int,
        seq: Long,
        nodeText: String?
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            restoreBubbleVisibility()
            handleExtractionResult(seq, tapY, nodeText, null)
            return
        }

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                ContextCompat.getMainExecutor(this),
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hwBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val softBitmap = try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            val copy = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap?.recycle()
                            copy
                        } catch (_: Exception) {
                            null
                        } finally {
                            runCatching { hwBuffer.close() }
                        }

                        restoreBubbleVisibility()

                        if (softBitmap == null || lookupSeq != seq) {
                            softBitmap?.recycle()
                            handleExtractionResult(seq, tapY, nodeText, null)
                            return
                        }

                        scope.launch {
                            val ocrHit = try {
                                recognizeAroundPoint(softBitmap, tapX, tapY)
                            } catch (_: Exception) {
                                null
                            } finally {
                                softBitmap.recycle()
                            }
                            if (lookupSeq == seq) {
                                handleExtractionResult(seq, tapY, nodeText, ocrHit)
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        restoreBubbleVisibility()
                        if (lookupSeq == seq) {
                            handleExtractionResult(seq, tapY, nodeText, null)
                        }
                    }
                }
            )
        } catch (_: Exception) {
            restoreBubbleVisibility()
            handleExtractionResult(seq, tapY, nodeText, null)
        }
    }

    private suspend fun recognizeAroundPoint(
        fullBitmap: Bitmap,
        tapX: Int,
        tapY: Int
    ): OcrHitResult? = withContext(Dispatchers.Default) {
        val bmpW = fullBitmap.width
        val bmpH = fullBitmap.height
        if (bmpW <= 0 || bmpH <= 0) return@withContext null

        val (screenW, screenH) = screenSize()
        val mappedX = if (screenW > 0 && screenW != bmpW) {
            ((tapX.toFloat() / screenW) * bmpW).roundToInt().coerceIn(0, bmpW - 1)
        } else {
            tapX.coerceIn(0, bmpW - 1)
        }
        val mappedY = if (screenH > 0 && screenH != bmpH) {
            ((tapY.toFloat() / screenH) * bmpH).roundToInt().coerceIn(0, bmpH - 1)
        } else {
            tapY.coerceIn(0, bmpH - 1)
        }

        val halfStrip = dp(180)
        val cropTop = (mappedY - halfStrip).coerceIn(0, (bmpH - 1).coerceAtLeast(0))
        val cropBottom = (mappedY + halfStrip).coerceIn(cropTop + 1, bmpH)
        val cropHeight = (cropBottom - cropTop).coerceAtLeast(1)

        val cropped = Bitmap.createBitmap(fullBitmap, 0, cropTop, bmpW, cropHeight)
        val localY = mappedY - cropTop

        try {
            val result = textRecognizer.process(InputImage.fromBitmap(cropped, 0)).awaitText()

            var bestElement: Text.Element? = null
            var bestElementLine: Text.Line? = null
            var bestElementBlock: Text.TextBlock? = null
            var bestElementDist = Float.MAX_VALUE

            var bestLine: Text.Line? = null
            var bestLineBlock: Text.TextBlock? = null
            var bestLineDist = Float.MAX_VALUE

            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val lBox = line.boundingBox
                    if (lBox != null) {
                        val lDist = distanceToRect(mappedX, localY, lBox)
                        if (lDist < bestLineDist) {
                            bestLineDist = lDist
                            bestLine = line
                            bestLineBlock = block
                        }
                    }
                    for (element in line.elements) {
                        val eBox = element.boundingBox ?: continue
                        val eDist = distanceToRect(mappedX, localY, eBox)
                        if (eDist < bestElementDist) {
                            bestElementDist = eDist
                            bestElement = element
                            bestElementLine = line
                            bestElementBlock = block
                        }
                    }
                }
            }

            val maxWordRadius = dpF(36f)
            val maxLineRadius = dpF(48f)

            if (bestElement != null && bestElementDist <= maxWordRadius) {
                OcrHitResult(
                    word = bestElement.text.trim(),
                    lineText = bestElementLine?.text?.trim().orEmpty(),
                    blockText = bestElementBlock?.text?.trim().orEmpty()
                )
            } else if (bestLine != null && bestLineDist <= maxLineRadius) {
                OcrHitResult(
                    word = "",
                    lineText = bestLine.text.trim(),
                    blockText = bestLineBlock?.text?.trim().orEmpty()
                )
            } else {
                null
            }
        } finally {
            cropped.recycle()
        }
    }

    private fun distanceToRect(px: Int, py: Int, rect: Rect): Float {
        val dx = when {
            px < rect.left -> (rect.left - px).toFloat()
            px > rect.right -> (px - rect.right).toFloat()
            else -> 0f
        }
        val dy = when {
            py < rect.top -> (rect.top - py).toFloat()
            py > rect.bottom -> (py - rect.bottom).toFloat()
            else -> 0f
        }
        return hypot(dx, dy)
    }

    private fun findNodeTextAt(tapX: Int, tapY: Int): String? {
        var bestText: String? = null
        var bestArea = Long.MAX_VALUE
        val rect = Rect()

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 40) return
            if (!node.isVisibleToUser) return

            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) return

            val containsPoint = rect.contains(tapX, tapY)
            if (containsPoint) {
                val raw = node.text?.toString()?.trim()
                    ?.ifBlank { node.contentDescription?.toString()?.trim() }
                    .orEmpty()
                if (raw.isNotBlank() && raw.any { it.isLetter() }) {
                    val area = rect.width().toLong() * rect.height().toLong()
                    if (area <= bestArea) {
                        bestArea = area
                        bestText = raw
                    }
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                visit(child, depth + 1)
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }

        val appWindows = runCatching { windows }.getOrNull()
        if (!appWindows.isNullOrEmpty()) {
            val ordered = appWindows
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
            for (win in ordered) {
                val root = win.root ?: continue
                val pkg = root.packageName?.toString()
                if (pkg == packageName) {
                    @Suppress("DEPRECATION")
                    runCatching { root.recycle() }
                    continue
                }
                visit(root, 0)
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
                if (!bestText.isNullOrBlank()) break
            }
        }

        if (bestText.isNullOrBlank()) {
            val root = rootInActiveWindow
            if (root != null && root.packageName?.toString() != packageName) {
                visit(root, 0)
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }

        return bestText?.replace(Regex("\\s+"), " ")?.trim()?.take(420)
    }

    private fun handleExtractionResult(
        seq: Long,
        tapY: Int,
        nodeText: String?,
        ocrHit: OcrHitResult?
    ) {
        if (lookupSeq != seq) return

        val cleanNode = nodeText?.trim().orEmpty()
        val cleanOcrWord = ocrHit?.word?.trim().orEmpty()
        val cleanOcrLine = ocrHit?.lineText?.trim().orEmpty()
        val cleanOcrBlock = ocrHit?.blockText?.trim().orEmpty()

        if (cleanNode.isEmpty() && cleanOcrWord.isEmpty() && cleanOcrLine.isEmpty()) {
            Toast.makeText(this, "Không thấy chữ tại vị trí vừa chạm", Toast.LENGTH_SHORT).show()
            return
        }

        // Quy tắc 2 chiều:
        // 1) Tiếng Việt -> tự động dịch CẢ CÂU sang tiếng Anh
        // 2) Tiếng Anh -> tự động dịch ĐÚNG TỪ vừa chạm sang tiếng Việt
        val viCandidate = when {
            isVietnameseText(cleanNode) -> cleanNode
            isVietnameseText(cleanOcrBlock) -> cleanOcrBlock
            isVietnameseText(cleanOcrLine) -> cleanOcrLine
            else -> null
        }

        if (!viCandidate.isNullOrBlank()) {
            showVietnameseSentenceTranslation(seq, tapY, viCandidate)
            return
        }

        // Tiếng Anh: ưu tiên từ lẻ chính xác từ OCR
        val wordKey = SharedWordDictionary.cleanLookupKey(cleanOcrWord)
        val contextSentence = cleanOcrLine.ifBlank { cleanNode }

        if (wordKey.isNotEmpty() && wordKey.any { it.isLetter() }) {
            showEnglishWordTranslation(seq, tapY, wordKey, contextSentence)
        } else {
            val fallbackTokens = SharedWordDictionary.tokenizeSentence(contextSentence)
                .filter { it.lookupKey.any { ch -> ch.isLetter() } }
            if (fallbackTokens.size == 1) {
                showEnglishWordTranslation(seq, tapY, fallbackTokens.first().lookupKey, contextSentence)
            } else if (contextSentence.isNotBlank()) {
                // Nếu chỉ lấy được cả câu tiếng Anh (không tách được tọa độ từ) -> dịch luôn câu đó
                showEnglishSentenceTranslation(seq, tapY, contextSentence)
            } else {
                Toast.makeText(this, "Không đọc được từ tại vị trí vừa chạm", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun isVietnameseText(text: String): Boolean {
        if (text.isBlank()) return false
        if (VIETNAMESE_DIACRITIC_REGEX.containsMatchIn(text)) return true

        // Hỗ trợ nhận diện thêm câu tiếng Việt gõ không dấu trên Zalo/Facebook (>= 2 từ thuần Việt)
        val tokens = text.lowercase()
            .split(Regex("[^a-z]+"))
            .filter { it.length >= 2 }
        val viHits = tokens.count { it in UNACCENTED_VI_WORDS }
        return viHits >= 2
    }

    // ==================== 4. THẺ HIỂN THỊ KẾT QUẢ DỊCH ====================

    private fun showVietnameseSentenceTranslation(
        seq: Long,
        tapY: Int,
        vietnameseSentence: String
    ) {
        currentSpeakText = ""
        currentCopyText = ""
        currentSaveCandidate = null
        currentAltFullEnSentence = ""

        resultBadgeView?.text = "🇻🇳 → 🇬🇧  Dịch cả câu (Việt → Anh)"
        resultBadgeView?.setTextColor(Color.parseColor("#7BE0A8"))
        resultHeaderTextView?.visibility = View.GONE
        resultSubMetaView?.visibility = View.GONE
        resultOriginalBox?.visibility = View.VISIBLE
        resultOriginalBox?.text = vietnameseSentence
        resultMainMeaningView?.text = "Đang dịch sang tiếng Anh..."
        resultSaveBtn?.visibility = View.GONE
        resultAltModeBtn?.visibility = View.GONE
        resultCopyBtn?.visibility = View.VISIBLE
        resultCopyBtn?.alpha = 0.5f
        resultSpeakBtn?.visibility = View.VISIBLE
        resultSpeakBtn?.alpha = 0.5f

        showResultCardNear(tapY)

        scope.launch {
            if (translator.modelStatus.value !is ModelStatus.Ready) {
                translator.ensureModelDownloaded()
            }
            val translatedEn = translator.translateViToEn(vietnameseSentence)
            if (lookupSeq != seq) return@launch
            if (translatedEn.isNotBlank()) {
                currentSpeakText = translatedEn
                currentCopyText = translatedEn
                resultMainMeaningView?.text = translatedEn
                resultCopyBtn?.alpha = 1f
                resultSpeakBtn?.alpha = 1f
            } else {
                resultMainMeaningView?.text =
                    "Chưa dịch được. Hãy mở SubTap kiểm tra gói dịch Anh ⇄ Việt đã tải xong chưa."
            }
            reclampResultCard()
        }
    }

    private fun showEnglishWordTranslation(
        seq: Long,
        tapY: Int,
        wordKey: String,
        contextSentence: String
    ) {
        val dictEntry = SharedWordDictionary.lookupWord(wordKey)
        val displayWord = dictEntry?.word ?: wordKey

        currentSpeakText = displayWord
        currentCopyText = ""
        currentAltFullEnSentence = if (contextSentence.split(Regex("\\s+")).size >= 2) {
            contextSentence
        } else {
            ""
        }

        resultBadgeView?.text = "🇬🇧 → 🇻🇳  Dịch từ (Anh → Việt)"
        resultBadgeView?.setTextColor(Color.parseColor("#9EC5FE"))
        resultHeaderTextView?.visibility = View.VISIBLE
        resultHeaderTextView?.text = displayWord
        resultOriginalBox?.visibility = View.GONE
        resultCopyBtn?.visibility = View.GONE
        resultSpeakBtn?.visibility = View.VISIBLE
        resultSpeakBtn?.alpha = 1f
        resultSaveBtn?.visibility = View.VISIBLE
        resultAltModeBtn?.visibility = if (currentAltFullEnSentence.isNotBlank()) View.VISIBLE else View.GONE
        resultAltModeBtn?.text = "Dịch cả câu"

        if (dictEntry != null) {
            resultSubMetaView?.visibility = View.VISIBLE
            resultSubMetaView?.text = "${dictEntry.ipa}  •  ${dictEntry.partOfSpeech}"
            resultMainMeaningView?.text = dictEntry.meaning
            currentSaveCandidate = SavedVocabItem(
                id = wordKey,
                word = dictEntry.word,
                ipa = dictEntry.ipa,
                partOfSpeech = dictEntry.partOfSpeech,
                meaning = dictEntry.meaning,
                exampleSentence = contextSentence
            )
            updateResultSaveButton(VocabRepository.isSaved(wordKey), enabled = true)
            showResultCardNear(tapY)
        } else {
            resultSubMetaView?.visibility = View.VISIBLE
            resultSubMetaView?.text = "Dịch offline (ML Kit)"
            resultMainMeaningView?.text = "Đang dịch từ này..."
            currentSaveCandidate = null
            updateResultSaveButton(VocabRepository.isSaved(wordKey), enabled = false)
            showResultCardNear(tapY)

            scope.launch {
                if (translator.modelStatus.value !is ModelStatus.Ready) {
                    translator.ensureModelDownloaded()
                }
                val meaning = translator.translate(wordKey)
                if (lookupSeq != seq) return@launch
                if (meaning.isNotBlank()) {
                    resultMainMeaningView?.text = meaning
                    currentSaveCandidate = SavedVocabItem(
                        id = wordKey,
                        word = wordKey,
                        meaning = meaning,
                        exampleSentence = contextSentence
                    )
                    updateResultSaveButton(VocabRepository.isSaved(wordKey), enabled = true)
                } else {
                    resultMainMeaningView?.text = "Chưa có nghĩa offline cho từ này."
                    updateResultSaveButton(false, enabled = false)
                }
                reclampResultCard()
            }
        }
    }

    private fun showEnglishSentenceTranslation(
        seq: Long,
        tapY: Int,
        englishSentence: String
    ) {
        currentSpeakText = englishSentence
        currentCopyText = ""
        currentSaveCandidate = null
        currentAltFullEnSentence = ""

        resultBadgeView?.text = "🇬🇧 → 🇻🇳  Dịch cả câu (Anh → Việt)"
        resultBadgeView?.setTextColor(Color.parseColor("#9EC5FE"))
        resultHeaderTextView?.visibility = View.GONE
        resultSubMetaView?.visibility = View.GONE
        resultOriginalBox?.visibility = View.VISIBLE
        resultOriginalBox?.text = englishSentence
        resultMainMeaningView?.text = "Đang dịch sang tiếng Việt..."
        resultSaveBtn?.visibility = View.GONE
        resultAltModeBtn?.visibility = View.GONE
        resultCopyBtn?.visibility = View.VISIBLE
        resultCopyBtn?.alpha = 0.5f
        resultSpeakBtn?.visibility = View.VISIBLE
        resultSpeakBtn?.alpha = 1f

        showResultCardNear(tapY)

        scope.launch {
            if (translator.modelStatus.value !is ModelStatus.Ready) {
                translator.ensureModelDownloaded()
            }
            val vi = translator.translate(englishSentence)
            if (lookupSeq != seq) return@launch
            if (vi.isNotBlank()) {
                currentCopyText = vi
                resultMainMeaningView?.text = vi
                resultCopyBtn?.alpha = 1f
            } else {
                resultMainMeaningView?.text = "Chưa dịch được câu này."
            }
            reclampResultCard()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildResultCard() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBox(
                fillColor = Color.argb(246, 24, 29, 41),
                radiusDp = 14f,
                strokeColor = Color.parseColor("#4C5873")
            )
            elevation = dpF(10f)
        }

        // Chạm ra bên ngoài thẻ kết quả -> tự động đóng
        card.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                hideResultCard()
                true
            } else {
                false
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        resultBadgeView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#BCC6D6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(10), dp(2), dp(4), dp(2))
            setOnClickListener { hideResultCard() }
        }

        topRow.addView(resultBadgeView)
        topRow.addView(closeBtn)

        resultHeaderTextView = TextView(this).apply {
            setTextColor(Color.parseColor("#FFE066"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, 0)
        }

        resultSubMetaView = TextView(this).apply {
            setTextColor(Color.parseColor("#AAB4C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.ITALIC)
            setPadding(0, dp(2), 0, 0)
        }

        resultOriginalBox = TextView(this).apply {
            setTextColor(Color.parseColor("#A7B4C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, dp(4))
        }

        resultMainMeaningView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setLineSpacing(dpF(2f), 1.05f)
            setPadding(0, dp(4), 0, dp(8))
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        resultSpeakBtn = makeActionChip("🔊 Nghe", Color.parseColor("#9EC5FE")) {
            if (isTtsReady && currentSpeakText.isNotBlank()) {
                tts?.speak(currentSpeakText, TextToSpeech.QUEUE_FLUSH, null, "subtap_screen_tts")
            }
        }

        resultSaveBtn = makeActionChip("⭐ Lưu vào sổ", Color.parseColor("#FFE066")) {
            val candidate = currentSaveCandidate ?: return@makeActionChip
            val savedNow = VocabRepository.toggleSave(applicationContext, candidate)
            updateResultSaveButton(savedNow, enabled = true)
        }

        resultCopyBtn = makeActionChip("📋 Sao chép", Color.parseColor("#7BE0A8")) {
            if (currentCopyText.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SubTap", currentCopyText))
                Toast.makeText(this, "Đã sao chép bản dịch", Toast.LENGTH_SHORT).show()
            }
        }

        resultAltModeBtn = makeActionChip("Dịch cả câu", Color.parseColor("#D5DCE6")) {
            val sentence = currentAltFullEnSentence
            if (sentence.isNotBlank()) {
                val seq = ++lookupSeq
                val y = resultParams?.y ?: (screenSize().second / 2)
                showEnglishSentenceTranslation(seq, y, sentence)
            }
        }

        actionRow.addView(resultSpeakBtn)
        actionRow.addView(resultSaveBtn)
        actionRow.addView(resultCopyBtn)
        actionRow.addView(resultAltModeBtn)

        card.addView(topRow)
        card.addView(resultHeaderTextView)
        card.addView(resultSubMetaView)
        card.addView(resultOriginalBox)
        card.addView(resultMainMeaningView)
        card.addView(actionRow)

        val (screenW, _) = screenSize()
        resultCard = card
        resultParams = WindowManager.LayoutParams(
            (screenW - dp(28)).coerceAtLeast(dp(260)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(120)
        }
    }

    private fun makeActionChip(label: String, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBox(Color.parseColor("#2B3345"), 8f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun updateResultSaveButton(isSaved: Boolean, enabled: Boolean) {
        val btn = resultSaveBtn ?: return
        when {
            !enabled -> {
                btn.text = "Đang dịch..."
                btn.setTextColor(Color.parseColor("#7D8798"))
                btn.background = roundedBox(Color.parseColor("#232938"), 8f)
            }
            isSaved -> {
                btn.text = "✓ Đã lưu"
                btn.setTextColor(Color.parseColor("#7BE0A8"))
                btn.background = roundedBox(Color.parseColor("#1D382B"), 8f)
            }
            else -> {
                btn.text = "⭐ Lưu vào sổ"
                btn.setTextColor(Color.parseColor("#FFE066"))
                btn.background = roundedBox(Color.parseColor("#2B3345"), 8f)
            }
        }
    }

    private fun showResultCardNear(tapY: Int) {
        val card = resultCard ?: return
        val lp = resultParams ?: return
        val (screenW, screenH) = screenSize()

        lp.width = (screenW - dp(28)).coerceAtLeast(dp(260))
        val targetY = if (tapY > screenH / 2) {
            (tapY - dp(195)).coerceAtLeast(safeTopY())
        } else {
            (tapY + dp(40)).coerceAtMost((screenH - dp(180)).coerceAtLeast(safeTopY()))
        }
        lp.y = targetY
        card.visibility = View.VISIBLE

        if (isResultAttached) {
            safeUpdateView(card, lp)
        } else {
            isResultAttached = runCatching { windowManager.addView(card, lp) }.isSuccess
        }
        card.post { reclampResultCard() }
    }

    private fun reclampResultCard() {
        val card = resultCard ?: return
        val lp = resultParams ?: return
        if (!isResultAttached) return
        val (_, screenH) = screenSize()
        val h = card.height
        if (h <= 0) return
        val maxY = (screenH - h - dp(16)).coerceAtLeast(safeTopY())
        val clamped = lp.y.coerceIn(safeTopY(), maxY)
        if (clamped != lp.y) {
            lp.y = clamped
            safeUpdateView(card, lp)
        }
    }

    private fun hideResultCard() {
        val card = resultCard ?: return
        if (!isResultAttached) return
        runCatching { windowManager.removeView(card) }
        isResultAttached = false
    }

    // ==================== TIỆN ÍCH GIAO DIỆN ====================

    private fun safeUpdateView(view: View, lp: WindowManager.LayoutParams) {
        runCatching { windowManager.updateViewLayout(view, lp) }
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun safeTopY(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBar = if (resId > 0) resources.getDimensionPixelSize(resId) else dp(24)
        return statusBar + dp(6)
    }

    private fun roundedBox(
        fillColor: Int,
        radiusDp: Float,
        strokeColor: Int? = null
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun circleDrawable(
        fillColor: Int,
        strokeColor: Int,
        strokeWidthDp: Int
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(dp(strokeWidthDp), strokeColor)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private fun dpF(value: Float): Float =
        value * resources.displayMetrics.density

    companion object {
        private val VIETNAMESE_DIACRITIC_REGEX = Regex(
            "[ăâđêôơưàáảãạằắẳẵặầấẩẫậèéẻẽẹềếểễệìíỉĩịòóỏõọồốổỗộờớởỡợùúủũụừứửữựỳýỷỹỵ" +
                "ĂÂĐÊÔƠƯÀÁẢÃẠẰẮẲẴẶẦẤẨẪẬÈÉẺẼẸỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌỒỐỔỖỘỜỚỞỠỢÙÚỦŨỤỪỨỬỮỰỲÝỶỸỴ]"
        )

        private val UNACCENTED_VI_WORDS = setOf(
            "khong", "duoc", "nguoi", "nhung", "chao", "truoc", "giup", "chuyen",
            "muon", "biet", "nhieu", "thuong", "ngay", "chua", "khac", "phai",
            "thich", "binh", "luan", "nhan", "dang", "viet", "cung", "vay",
            "roi", "nhe", "nha", "cam", "moi", "nhanh", "qua", "the"
        )
    }
}
