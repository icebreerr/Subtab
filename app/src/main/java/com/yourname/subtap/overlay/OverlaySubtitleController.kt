package com.yourname.subtap.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.yourname.subtap.data.SavedVocabItem
import com.yourname.subtap.data.SharedWordDictionary
import com.yourname.subtap.data.WordEntry
import com.yourname.subtap.engine.LiveSubtitleState
import kotlin.math.abs
import kotlin.math.roundToInt

private data class WordSpanRange(
    val start: Int,
    val end: Int,
    val display: String,
    val lookupKey: String,
    val isFromPreviousLine: Boolean
)

/**
 * Cửa sổ phụ đề nổi dịch Live (v0.12):
 * - Chạm ra ngoài phạm vi thẻ nghĩa popup (trên video bên dưới hoặc vùng trống khung phụ đề) tự đóng ngay.
 * - Khi đang đóng băng câu để tra từ (hoặc tạm dừng), hiện thêm thanh Live thời gian thực ngay trên cùng
 *   tiếp tục chạy liên tục câu tiếng Anh + tiếng Việt đang diễn ra.
 */
class OverlaySubtitleController(
    context: Context,
    private val onLookupStart: () -> Unit,
    private val onLookupEnd: () -> Unit,
    private val onTranslateWord: (word: String, onResult: (String?) -> Unit) -> Unit,
    private val onSpeakWord: (String) -> Unit,
    private val onToggleSaveWord: (SavedVocabItem) -> Boolean,
    private val isWordSaved: (String) -> Boolean,
    private val onTogglePause: () -> Unit,
    private val onCloseAndStop: () -> Unit
) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop

    private var fontSizeSp: Float = prefs.getFloat(KEY_FONT_SIZE, 16.5f).coerceIn(13f, 23f)
    private var opacityLevel: Int = prefs.getInt(KEY_OPACITY_LEVEL, 0).coerceIn(0, 2)
    private var savedPosX: Int = prefs.getInt(KEY_POS_X, -1)
    private var savedPosY: Int = prefs.getInt(KEY_POS_Y, -1)
    private var savedWidthPx: Int = prefs.getInt(KEY_WIDTH_PX, -1)
    private var savedHeightPx: Int = prefs.getInt(KEY_HEIGHT_PX_V2, -1)

    private var currentWidthPx: Int = 0
    private var currentCardHeightPx: Int = 0
    private var showPreviousVietnamese: Boolean = true

    private var isShowing = false
    private var isCollapsed = false
    private var currentState = LiveSubtitleState()

    private var renderedPrevEnglish = ""
    private var renderedPrevVietnamese = ""
    private var renderedStable = ""
    private var renderedTail = ""

    private var prevWordSpans: List<WordSpanRange> = emptyList()
    private var liveWordSpans: List<WordSpanRange> = emptyList()
    private var selectedToken: WordSpanRange? = null
    private var activeLookupSeq = 0L

    private var currentPopupWord = ""
    private var currentPopupIpa = ""
    private var currentPopupPos = ""
    private var currentPopupMeaning = ""
    private var currentPopupExample = ""

    private var params: WindowManager.LayoutParams? = null
    private lateinit var rootContainer: OverlayRootLayout
    private lateinit var subtitleCard: LinearLayout
    private lateinit var liveTickerBar: LinearLayout
    private lateinit var liveTickerStatusView: TextView
    private lateinit var liveTickerEnglishView: TextView
    private lateinit var liveTickerVietnameseView: TextView

    private lateinit var prevScrollView: ScrollView
    private lateinit var liveEnglishScrollView: ScrollView
    private lateinit var liveViScrollView: ScrollView
    private lateinit var wordCard: LinearLayout
    private lateinit var miniPill: TextView

    private lateinit var statusDotView: TextView
    private lateinit var statusLabelView: TextView
    private lateinit var opacityBtn: TextView
    private lateinit var pauseBtn: TextView

    private lateinit var prevEnglishTextView: TextView
    private lateinit var prevVietnameseTextView: TextView
    private lateinit var liveEnglishTextView: TextView
    private lateinit var liveVietnameseTextView: TextView
    private lateinit var resizeHintView: TextView
    private lateinit var resizeHandleView: TextView

    private lateinit var wordTitleView: TextView
    private lateinit var wordSpeakBtn: TextView
    private lateinit var wordSaveBtn: TextView
    private lateinit var wordMetaView: TextView
    private lateinit var wordSourceView: TextView
    private lateinit var wordMeaningView: TextView

    /** View gốc bắt sự kiện chạm bên ngoài cửa sổ nổi (ACTION_OUTSIDE) để tự đóng popup tra từ. */
    private inner class OverlayRootLayout(context: Context) : LinearLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE && selectedToken != null) {
                dismissWordCard(notifyEnd = true)
                return false
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    init {
        buildViews()
    }

    val isVisible: Boolean
        get() = isShowing

    fun setShowPreviousVietnamese(show: Boolean) {
        runOnMain {
            showPreviousVietnamese = show
            prevVietnameseTextView.visibility = if (show) View.VISIBLE else View.GONE
            if (isShowing) {
                renderPreviousVietnamese()
            }
        }
    }

    fun show() {
        runOnMain {
            if (!Settings.canDrawOverlays(appContext)) return@runOnMain
            if (isShowing) {
                renderSubtitle(currentState)
                return@runOnMain
            }

            isCollapsed = false
            val (screenW, screenH) = screenSize()
            currentWidthPx = resolveWidth(screenW)
            currentCardHeightPx = resolveHeight(screenH)

            val defaultX = ((screenW - currentWidthPx) / 2).coerceAtLeast(dp(4))
            val defaultY = safeTopY() + dp(6)
            val maxX = (screenW - currentWidthPx - dp(4)).coerceAtLeast(dp(4))
            val maxY = (screenH - currentCardHeightPx - dp(12)).coerceAtLeast(safeTopY())

            val initialX = (if (savedPosX >= 0) savedPosX else defaultX).coerceIn(dp(4), maxX)
            val initialY = (if (savedPosY >= 0) savedPosY else defaultY).coerceIn(safeTopY(), maxY)

            val lp = WindowManager.LayoutParams(
                currentWidthPx,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initialX
                y = initialY
            }

            params = lp
            applyCardDimensions()
            applyBackgroundAndTypography()
            prevVietnameseTextView.visibility = if (showPreviousVietnamese) View.VISIBLE else View.GONE
            liveTickerBar.visibility = View.GONE
            wordCard.visibility = View.GONE
            subtitleCard.visibility = View.VISIBLE
            miniPill.visibility = View.GONE

            val added = runCatching { windowManager.addView(rootContainer, lp) }.isSuccess
            if (added) {
                isShowing = true
                renderSubtitle(currentState)
            }
        }
    }

    fun hide() {
        runOnMain {
            if (!isShowing) return@runOnMain
            dismissWordCard(notifyEnd = false)
            runCatching { windowManager.removeView(rootContainer) }
            isShowing = false
        }
    }

    fun onConfigurationChanged() {
        runOnMain {
            if (!isShowing) return@runOnMain
            val lp = params ?: return@runOnMain
            val (screenW, screenH) = screenSize()
            if (!isCollapsed) {
                currentWidthPx = resolveWidth(screenW)
                currentCardHeightPx = resolveHeight(screenH)
                lp.width = currentWidthPx
                applyCardDimensions()
                lp.gravity = Gravity.TOP or Gravity.START
                val maxX = (screenW - currentWidthPx - dp(4)).coerceAtLeast(dp(4))
                lp.x = lp.x.coerceIn(dp(4), maxX)
            }
            lp.y = lp.y.coerceIn(safeTopY(), (screenH - dp(80)).coerceAtLeast(safeTopY()))
            safeUpdateLayout()
            rootContainer.post { clampOverlayBounds() }
        }
    }

    fun renderSubtitle(state: LiveSubtitleState) {
        runOnMain {
            currentState = state
            if (!isShowing) return@runOnMain

            val isFrozen = state.isEffectivelyFrozen
            val dotColor = if (isFrozen) Color.parseColor("#FFE066") else Color.parseColor("#7BE0A8")
            statusDotView.setTextColor(dotColor)
            pauseBtn.text = if (state.isManuallyPaused) "▶" else "⏸"
            pauseBtn.setTextColor(
                if (state.isManuallyPaused) Color.parseColor("#FFE066") else Color.WHITE
            )

            miniPill.text = if (isFrozen) "● SubTap (giữ)" else "● SubTap"
            miniPill.setTextColor(dotColor)

            // Luôn cập nhật thanh Live thời gian thực ở trên cùng khi đang giữ câu để tra từ / tạm dừng
            renderLiveTicker(state)

            // Khi thẻ dịch từ đang mở thì đóng băng hoàn toàn 2 tầng câu phía dưới
            if (selectedToken == null) {
                val prevChanged = renderedPrevEnglish != state.previousLine?.english.orEmpty() ||
                    renderedPrevVietnamese != state.previousLine?.vietnamese.orEmpty()

                renderedPrevEnglish = state.previousLine?.english.orEmpty()
                renderedPrevVietnamese = state.previousLine?.vietnamese.orEmpty()
                renderedStable = state.stableEnglish
                renderedTail = state.liveTailEnglish

                renderPreviousEnglishSpans()
                renderPreviousVietnamese()
                renderLiveEnglishSpans()

                val viText = when {
                    state.vietnameseDraft.isNotBlank() -> state.vietnameseDraft
                    state.fullEnglishText.isBlank() -> "Mở video hoặc livestream tiếng Anh để bắt đầu dịch..."
                    else -> "Đang dịch..."
                }
                liveVietnameseTextView.text = viText
                liveVietnameseTextView.setTextColor(
                    when {
                        state.vietnameseDraft.isBlank() -> Color.parseColor("#8A96AA")
                        !state.isTranslationFinal -> Color.parseColor("#C2CEE0")
                        else -> Color.parseColor("#F1F5FA")
                    }
                )

                if (prevChanged) {
                    prevScrollView.post { prevScrollView.scrollTo(0, 0) }
                }
                if (!isFrozen) {
                    liveEnglishScrollView.post { liveEnglishScrollView.fullScroll(View.FOCUS_DOWN) }
                    liveViScrollView.post { liveViScrollView.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
    }

    private fun renderLiveTicker(state: LiveSubtitleState) {
        val showTicker = state.isEffectivelyFrozen
        liveTickerBar.visibility = if (showTicker) View.VISIBLE else View.GONE
        if (!showTicker) return

        liveTickerStatusView.text = if (state.isFrozenForLookup) {
            "⏸ Giữ câu bên dưới • chạm ngoài để đóng"
        } else {
            "⏸ Đang tạm dừng bên dưới"
        }

        val stable = state.liveTickerStableEnglish.trim()
        val tail = state.liveTickerTailEnglish.trim()
        if (stable.isEmpty() && tail.isEmpty()) {
            liveTickerEnglishView.text = "Đang lắng nghe livestream thời gian thực..."
            liveTickerEnglishView.setTextColor(Color.parseColor("#8AA39B"))
        } else {
            val builder = SpannableStringBuilder()
            if (stable.isNotEmpty()) {
                val start = builder.length
                builder.append(stable)
                builder.setSpan(
                    ForegroundColorSpan(Color.WHITE),
                    start,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (tail.isNotEmpty()) {
                if (builder.isNotEmpty()) builder.append(' ')
                val start = builder.length
                builder.append(tail)
                builder.setSpan(
                    ForegroundColorSpan(Color.parseColor("#9EC5FE")),
                    start,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            liveTickerEnglishView.text = builder
        }

        val liveVi = state.liveTickerVietnamese.trim()
        liveTickerVietnameseView.text = if (liveVi.isNotEmpty()) {
            liveVi
        } else if (stable.isNotEmpty() || tail.isNotEmpty()) {
            "Đang dịch trực tiếp..."
        } else {
            ""
        }
        liveTickerVietnameseView.visibility =
            if (liveTickerVietnameseView.text.isNotBlank()) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildViews() {
        rootContainer = OverlayRootLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setOnClickListener {
                if (selectedToken != null) dismissWordCard(notifyEnd = true)
            }
        }

        val dismissIfOpenListener = View.OnClickListener {
            if (selectedToken != null) {
                dismissWordCard(notifyEnd = true)
            }
        }

        // --- Thẻ dịch từng từ nổi ngay trên/dưới phụ đề ---
        wordCard = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val wordHeader = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        wordTitleView = TextView(appContext).apply {
            setTextColor(Color.parseColor("#FFE066"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val wordCloseBtn = TextView(appContext).apply {
            text = "✕"
            setTextColor(Color.parseColor("#BCC6D6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(10), dp(4), dp(4), dp(4))
            setOnClickListener { dismissWordCard(notifyEnd = true) }
        }

        wordHeader.addView(wordTitleView)
        wordHeader.addView(wordCloseBtn)

        wordSourceView = TextView(appContext).apply {
            setTextColor(Color.parseColor("#7BE0A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.ITALIC)
            setPadding(0, dp(2), 0, 0)
        }

        wordMetaView = TextView(appContext).apply {
            setTextColor(Color.parseColor("#AAB4C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.ITALIC)
            setPadding(0, dp(2), 0, 0)
        }

        wordMeaningView = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setPadding(0, dp(4), 0, 0)
        }

        val wordActionRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        wordSpeakBtn = TextView(appContext).apply {
            text = "🔊 Nghe"
            setTextColor(Color.parseColor("#9EC5FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedBox(Color.parseColor("#2B3345"), 8f)
            setOnClickListener {
                if (currentPopupWord.isNotBlank()) onSpeakWord(currentPopupWord)
            }
        }

        wordSaveBtn = TextView(appContext).apply {
            text = "⭐ Lưu vào sổ"
            setTextColor(Color.parseColor("#FFE066"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedBox(Color.parseColor("#2B3345"), 8f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
            }
            setOnClickListener {
                val tok = selectedToken ?: return@setOnClickListener
                if (currentPopupMeaning.isBlank()) return@setOnClickListener
                val savedNow = onToggleSaveWord(
                    SavedVocabItem(
                        id = tok.lookupKey,
                        word = currentPopupWord.ifBlank { tok.lookupKey },
                        ipa = currentPopupIpa,
                        partOfSpeech = currentPopupPos,
                        meaning = currentPopupMeaning,
                        exampleSentence = currentPopupExample
                    )
                )
                updateSaveButtonVisual(isSaved = savedNow, canSave = true)
            }
        }

        wordActionRow.addView(wordSpeakBtn)
        wordActionRow.addView(wordSaveBtn)

        wordCard.addView(wordHeader)
        wordCard.addView(wordSourceView)
        wordCard.addView(wordMetaView)
        wordCard.addView(wordMeaningView)
        wordCard.addView(wordActionRow)

        // --- Hộp phụ đề chính: chiều cao cố định 2/5 màn hình, chia tầng chống nhảy chữ ---
        subtitleCard = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(4))
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(300)
            )
        }

        val headerRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val dragHandleArea = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(3), dp(4), dp(3))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        statusDotView = TextView(appContext).apply {
            text = "●"
            setTextColor(Color.parseColor("#7BE0A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }

        statusLabelView = TextView(appContext).apply {
            text = " SubTap Live"
            setTextColor(Color.parseColor("#DCE3EE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        dragHandleArea.addView(statusDotView)
        dragHandleArea.addView(statusLabelView)
        attachFreeDrag(dragHandleArea)

        val fontDownBtn = makeHeaderButton("A-") {
            fontSizeSp = (fontSizeSp - 1.5f).coerceAtLeast(13f)
            prefs.edit().putFloat(KEY_FONT_SIZE, fontSizeSp).apply()
            applyBackgroundAndTypography()
        }

        val fontUpBtn = makeHeaderButton("A+") {
            fontSizeSp = (fontSizeSp + 1.5f).coerceAtMost(23f)
            prefs.edit().putFloat(KEY_FONT_SIZE, fontSizeSp).apply()
            applyBackgroundAndTypography()
        }

        opacityBtn = makeHeaderButton(opacityLabel()) {
            opacityLevel = (opacityLevel + 1) % 3
            prefs.edit().putInt(KEY_OPACITY_LEVEL, opacityLevel).apply()
            opacityBtn.text = opacityLabel()
            applyBackgroundAndTypography()
        }

        pauseBtn = makeHeaderButton("⏸") {
            onTogglePause()
        }

        val collapseBtn = makeHeaderButton("—") {
            collapseToPill()
        }

        val closeBtn = makeHeaderButton("✕", Color.parseColor("#FF9B9B")) {
            onCloseAndStop()
        }

        headerRow.addView(dragHandleArea)
        headerRow.addView(fontDownBtn)
        headerRow.addView(fontUpBtn)
        headerRow.addView(opacityBtn)
        headerRow.addView(pauseBtn)
        headerRow.addView(collapseBtn)
        headerRow.addView(closeBtn)

        // ===== THANH LIVE THỜI GIAN THỰC Ở TRÊN CÙNG (HIỆN KHI ĐANG GIỮ CÂU ĐỂ TRA TỪ) =====
        liveTickerBar = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(4), dp(8), dp(5))
            background = roundedBox(
                fillColor = Color.argb(215, 18, 38, 32),
                radiusDp = 8f,
                strokeColor = Color.parseColor("#3B8F6B")
            )
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
            }
        }

        val tickerTopRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val tickerLiveBadge = TextView(appContext).apply {
            text = "● LIVE TRỰC TIẾP"
            setTextColor(Color.parseColor("#7BE0A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
        }

        liveTickerStatusView = TextView(appContext).apply {
            text = "⏸ Giữ câu bên dưới • chạm ngoài để đóng"
            setTextColor(Color.parseColor("#FFE066"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
        }

        tickerTopRow.addView(tickerLiveBadge)
        tickerTopRow.addView(liveTickerStatusView)

        liveTickerEnglishView = TextView(appContext).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(2), 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        liveTickerVietnameseView = TextView(appContext).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(Color.parseColor("#C9F2DC"))
            setPadding(0, dp(1), 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        liveTickerBar.addView(tickerTopRow)
        liveTickerBar.addView(liveTickerEnglishView)
        liveTickerBar.addView(liveTickerVietnameseView)

        // ===== TẦNG 1 (CỐ ĐỊNH 42%): CÂU HOÀN THIỆN PHÍA TRƯỚC (ANH + VIỆT) =====
        val prevSection = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = roundedBox(Color.argb(65, 255, 255, 255), 8f)
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.42f
            )
        }

        val prevBadge = TextView(appContext).apply {
            text = "CÂU VỪA XONG"
            setTextColor(Color.parseColor("#7D8CA3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        prevEnglishTextView = TextView(appContext).apply {
            gravity = Gravity.START or Gravity.TOP
            setTextColor(Color.parseColor("#B6C2D6"))
            setLineSpacing(dpF(1.5f), 1.05f)
            setPadding(0, dp(2), 0, dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        attachEnglishWordTap(prevEnglishTextView, isFromPreviousLine = true)

        prevVietnameseTextView = TextView(appContext).apply {
            gravity = Gravity.START or Gravity.TOP
            setTextColor(Color.parseColor("#8D9EB8"))
            setLineSpacing(dpF(1f), 1.04f)
            setPadding(0, dp(1), 0, dp(2))
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val prevContentCol = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(prevEnglishTextView)
            addView(prevVietnameseTextView)
        }

        prevScrollView = ScrollView(appContext).apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(prevContentCol)
        }

        prevSection.addView(prevBadge)
        prevSection.addView(prevScrollView)

        val sectionDivider = View(appContext).apply {
            setBackgroundColor(Color.parseColor("#334157"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(5)
                bottomMargin = dp(5)
            }
        }

        // ===== TẦNG 2 (CỐ ĐỊNH 58%): VÙNG ĐANG LIVE (GHIM CỐ ĐỊNH VỊ TRÍ TỪ MỚI) =====
        val liveSection = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.58f
            )
        }

        val liveBadge = TextView(appContext).apply {
            text = "● ĐANG LIVE"
            setTextColor(Color.parseColor("#9EC5FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        liveEnglishTextView = TextView(appContext).apply {
            gravity = Gravity.START or Gravity.TOP
            setTextColor(Color.WHITE)
            setLineSpacing(dpF(2f), 1.06f)
            setPadding(0, dp(2), 0, dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        attachEnglishWordTap(liveEnglishTextView, isFromPreviousLine = false)

        liveEnglishScrollView = ScrollView(appContext).apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.54f
            )
            addView(liveEnglishTextView)
        }

        val liveSubDivider = View(appContext).apply {
            setBackgroundColor(Color.parseColor("#253042"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(3)
                bottomMargin = dp(3)
            }
        }

        liveVietnameseTextView = TextView(appContext).apply {
            gravity = Gravity.START or Gravity.TOP
            setTextColor(Color.parseColor("#F1F5FA"))
            setLineSpacing(dpF(1.5f), 1.05f)
            setPadding(0, dp(1), 0, dp(2))
            setOnClickListener(dismissIfOpenListener)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        liveViScrollView = ScrollView(appContext).apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.46f
            )
            addView(liveVietnameseTextView)
        }

        liveSection.addView(liveBadge)
        liveSection.addView(liveEnglishScrollView)
        liveSection.addView(liveSubDivider)
        liveSection.addView(liveViScrollView)

        val footerRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        resizeHintView = TextView(appContext).apply {
            text = "Cố định 2/5 • kéo ⤡ đổi cỡ • đúp đặt lại"
            setTextColor(Color.parseColor("#7D8A9E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), dp(3), dp(6), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        attachFreeDrag(resizeHintView)

        resizeHandleView = TextView(appContext).apply {
            text = "⤡"
            setTextColor(Color.parseColor("#FFE066"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(2), dp(6), dp(2))
            background = roundedBox(Color.parseColor("#24FFE066"), 8f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        attachCornerResize(resizeHandleView)

        footerRow.addView(resizeHintView)
        footerRow.addView(resizeHandleView)

        subtitleCard.addView(headerRow)
        subtitleCard.addView(liveTickerBar)
        subtitleCard.addView(prevSection)
        subtitleCard.addView(sectionDivider)
        subtitleCard.addView(liveSection)
        subtitleCard.addView(footerRow)

        // --- Viên thuốc thu gọn ---
        miniPill = TextView(appContext).apply {
            text = "● SubTap"
            setTextColor(Color.parseColor("#7BE0A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        attachPillTapAndDrag(miniPill)

        rootContainer.addView(subtitleCard)
        rootContainer.addView(wordCard)
        rootContainer.addView(miniPill)

        applyBackgroundAndTypography()
    }

    private fun applyCardDimensions() {
        val lpCard = subtitleCard.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, currentCardHeightPx)
        lpCard.width = LinearLayout.LayoutParams.MATCH_PARENT
        lpCard.height = currentCardHeightPx
        subtitleCard.layoutParams = lpCard
        subtitleCard.requestLayout()
    }

    private fun resolveWidth(screenW: Int): Int {
        val minW = minWidthPx()
        val maxW = maxWidthPx(screenW)
        val defaultW = (screenW - dp(16)).coerceIn(minW, maxW)
        return if (savedWidthPx > 0) savedWidthPx.coerceIn(minW, maxW) else defaultW
    }

    /** Chiều cao mặc định đúng 2/5 (40%) chiều cao màn hình. */
    private fun resolveHeight(screenH: Int): Int {
        val minH = minHeightPx()
        val maxH = maxHeightPx(screenH)
        val defaultH = (screenH * 0.40f).roundToInt().coerceIn(minH, maxH)
        return if (savedHeightPx > 0) savedHeightPx.coerceIn(minH, maxH) else defaultH
    }

    private fun minWidthPx(): Int = dp(245)
    private fun maxWidthPx(screenW: Int): Int = (screenW - dp(8)).coerceAtLeast(minWidthPx())
    private fun minHeightPx(): Int = dp(185)
    private fun maxHeightPx(screenH: Int): Int =
        (screenH * 0.78f).roundToInt().coerceAtLeast(minHeightPx())

    private fun updateSaveButtonVisual(isSaved: Boolean, canSave: Boolean) {
        when {
            !canSave -> {
                wordSaveBtn.text = "Đang dịch..."
                wordSaveBtn.setTextColor(Color.parseColor("#7D8798"))
                wordSaveBtn.background = roundedBox(Color.parseColor("#232938"), 8f)
            }
            isSaved -> {
                wordSaveBtn.text = "✓ Đã lưu"
                wordSaveBtn.setTextColor(Color.parseColor("#7BE0A8"))
                wordSaveBtn.background = roundedBox(Color.parseColor("#1D382B"), 8f)
            }
            else -> {
                wordSaveBtn.text = "⭐ Lưu vào sổ"
                wordSaveBtn.setTextColor(Color.parseColor("#FFE066"))
                wordSaveBtn.background = roundedBox(Color.parseColor("#2B3345"), 8f)
            }
        }
    }

    private fun makeHeaderButton(
        label: String,
        textColor: Int = Color.parseColor("#DCE3EE"),
        onClick: () -> Unit
    ): TextView {
        return TextView(appContext).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(3), dp(5), dp(3))
            background = roundedBox(Color.parseColor("#2AFFFFFF"), 6f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(3)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun opacityLabel(): String = when (opacityLevel) {
        0 -> "85%"
        1 -> "65%"
        else -> "45%"
    }

    private fun applyBackgroundAndTypography() {
        val bgAlpha = when (opacityLevel) {
            0 -> 218
            1 -> 166
            else -> 115
        }
        subtitleCard.background = roundedBox(
            fillColor = Color.argb(bgAlpha, 12, 16, 24),
            radiusDp = 14f,
            strokeColor = Color.argb((bgAlpha + 25).coerceAtMost(255), 57, 65, 84)
        )
        wordCard.background = roundedBox(
            fillColor = Color.argb(242, 27, 33, 46),
            radiusDp = 12f,
            strokeColor = Color.parseColor("#4A556E")
        )
        miniPill.background = roundedBox(
            fillColor = Color.argb(226, 16, 20, 29),
            radiusDp = 20f,
            strokeColor = Color.parseColor("#4A556E")
        )

        liveTickerEnglishView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (fontSizeSp - 3f).coerceIn(11.5f, 15.5f)
        )
        liveTickerVietnameseView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (fontSizeSp - 4f).coerceIn(10.5f, 14f)
        )
        prevEnglishTextView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (fontSizeSp - 2f).coerceAtLeast(11.5f)
        )
        prevVietnameseTextView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (fontSizeSp - 3f).coerceAtLeast(11f)
        )
        liveEnglishTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
        liveVietnameseTextView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (fontSizeSp - 2f).coerceAtLeast(11.5f)
        )
    }

    private fun renderPreviousEnglishSpans() {
        val prevTokens = SharedWordDictionary.tokenizeSentence(renderedPrevEnglish)
        if (prevTokens.isEmpty()) {
            prevWordSpans = emptyList()
            prevEnglishTextView.text = "Câu vừa nghe xong sẽ lưu tại đây..."
            prevEnglishTextView.setTextColor(Color.parseColor("#657287"))
            return
        }

        val builder = SpannableStringBuilder()
        val spans = mutableListOf<WordSpanRange>()
        val selected = selectedToken

        for (token in prevTokens) {
            if (builder.isNotEmpty()) builder.append(' ')
            val start = builder.length
            builder.append(token.display)
            val end = builder.length
            val isSelected = selected != null &&
                selected.isFromPreviousLine &&
                selected.start == start &&
                selected.end == end &&
                selected.lookupKey == token.lookupKey

            val fgColor = if (isSelected) Color.parseColor("#FFE066") else Color.parseColor("#C2CEE0")
            builder.setSpan(ForegroundColorSpan(fgColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (isSelected) {
                builder.setSpan(
                    BackgroundColorSpan(Color.parseColor("#55FFE066")),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            spans.add(
                WordSpanRange(
                    start = start,
                    end = end,
                    display = token.display,
                    lookupKey = token.lookupKey,
                    isFromPreviousLine = true
                )
            )
        }

        prevWordSpans = spans
        prevEnglishTextView.text = builder
    }

    private fun renderPreviousVietnamese() {
        prevVietnameseTextView.visibility = if (showPreviousVietnamese) View.VISIBLE else View.GONE
        if (!showPreviousVietnamese) return

        prevVietnameseTextView.text = when {
            renderedPrevVietnamese.isNotBlank() -> renderedPrevVietnamese
            renderedPrevEnglish.isNotBlank() -> "Đang hoàn thiện bản dịch câu trước..."
            else -> ""
        }
        prevVietnameseTextView.setTextColor(
            if (renderedPrevVietnamese.isNotBlank()) Color.parseColor("#9CB0CC")
            else Color.parseColor("#6E7C91")
        )
    }

    private fun renderLiveEnglishSpans() {
        val stableTokens = SharedWordDictionary.tokenizeSentence(renderedStable)
        val tailTokens = SharedWordDictionary.tokenizeSentence(renderedTail)
        if (stableTokens.isEmpty() && tailTokens.isEmpty()) {
            liveWordSpans = emptyList()
            liveEnglishTextView.text = "Đang lắng nghe giọng nói tiếng Anh..."
            liveEnglishTextView.setTextColor(Color.parseColor("#8A96AA"))
            return
        }

        val builder = SpannableStringBuilder()
        val spans = mutableListOf<WordSpanRange>()
        val selected = selectedToken

        fun appendTokens(tokens: List<com.yourname.subtap.data.WordToken>, defaultColor: Int) {
            for (token in tokens) {
                if (builder.isNotEmpty()) builder.append(' ')
                val start = builder.length
                builder.append(token.display)
                val end = builder.length
                val isSelected = selected != null &&
                    !selected.isFromPreviousLine &&
                    selected.start == start &&
                    selected.end == end &&
                    selected.lookupKey == token.lookupKey

                val fgColor = if (isSelected) Color.parseColor("#FFE066") else defaultColor
                builder.setSpan(ForegroundColorSpan(fgColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (isSelected) {
                    builder.setSpan(
                        BackgroundColorSpan(Color.parseColor("#55FFE066")),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                spans.add(
                    WordSpanRange(
                        start = start,
                        end = end,
                        display = token.display,
                        lookupKey = token.lookupKey,
                        isFromPreviousLine = false
                    )
                )
            }
        }

        appendTokens(stableTokens, defaultColor = Color.WHITE)
        appendTokens(tailTokens, defaultColor = Color.parseColor("#9EC5FE"))

        liveWordSpans = spans
        liveEnglishTextView.text = builder
    }

    private fun handleWordTapped(range: WordSpanRange) {
        if (range.lookupKey.isBlank()) return
        val current = selectedToken
        if (current != null &&
            current.isFromPreviousLine == range.isFromPreviousLine &&
            current.start == range.start &&
            current.end == range.end &&
            current.lookupKey == range.lookupKey
        ) {
            dismissWordCard(notifyEnd = true)
            return
        }

        val wasOpen = current != null
        selectedToken = range
        if (!wasOpen) {
            onLookupStart()
        }
        renderPreviousEnglishSpans()
        renderLiveEnglishSpans()
        positionAndShowWordCard(range)
    }

    private fun positionAndShowWordCard(range: WordSpanRange) {
        val lp = params ?: return
        val (_, screenH) = screenSize()
        val spaceBelow = screenH - (lp.y + currentCardHeightPx)
        val placeAbove = spaceBelow < dp(155) && lp.y > spaceBelow

        if (wordCard.parent != null) {
            rootContainer.removeView(wordCard)
        }
        val cardLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            if (placeAbove) bottomMargin = dp(8) else topMargin = dp(8)
        }
        wordCard.layoutParams = cardLp
        if (placeAbove) {
            rootContainer.addView(wordCard, 0)
        } else {
            val subtitleIdx = rootContainer.indexOfChild(subtitleCard).coerceAtLeast(0)
            rootContainer.addView(wordCard, subtitleIdx + 1)
        }

        val dictEntry: WordEntry? = SharedWordDictionary.lookupWord(range.lookupKey)
        val seq = ++activeLookupSeq
        currentPopupWord = dictEntry?.word ?: range.lookupKey
        currentPopupIpa = dictEntry?.ipa.orEmpty()
        currentPopupPos = dictEntry?.partOfSpeech.orEmpty()
        currentPopupExample = if (range.isFromPreviousLine) {
            renderedPrevEnglish
        } else {
            listOf(renderedStable, renderedTail).filter { it.isNotBlank() }.joinToString(" ")
        }
        wordTitleView.text = currentPopupWord

        if (dictEntry != null) {
            currentPopupMeaning = dictEntry.meaning
            wordSourceView.visibility = View.VISIBLE
            wordSourceView.text = "Từ điển có sẵn"
            wordMetaView.visibility = View.VISIBLE
            wordMetaView.text = "${dictEntry.ipa}  •  ${dictEntry.partOfSpeech}"
            wordMeaningView.text = dictEntry.meaning
            updateSaveButtonVisual(isSaved = isWordSaved(range.lookupKey), canSave = true)
        } else {
            currentPopupMeaning = ""
            wordSourceView.visibility = View.VISIBLE
            wordSourceView.text = "Dịch offline (ML Kit)"
            wordMetaView.visibility = View.GONE
            wordMeaningView.text = "Đang dịch từ này..."
            updateSaveButtonVisual(isSaved = isWordSaved(range.lookupKey), canSave = false)
            onTranslateWord(range.lookupKey) { result ->
                runOnMain {
                    if (activeLookupSeq != seq || selectedToken == null) return@runOnMain
                    if (!result.isNullOrBlank()) {
                        currentPopupMeaning = result
                        wordMeaningView.text = result
                        updateSaveButtonVisual(isSaved = isWordSaved(range.lookupKey), canSave = true)
                    } else {
                        wordMeaningView.text =
                            "Chưa có bản dịch (kiểm tra gói dịch Anh–Việt trong app SubTap)."
                        updateSaveButtonVisual(isSaved = false, canSave = false)
                    }
                    rootContainer.post { clampOverlayBounds() }
                }
            }
        }

        wordCard.visibility = View.VISIBLE
        rootContainer.post { clampOverlayBounds() }
    }

    private fun dismissWordCard(notifyEnd: Boolean) {
        activeLookupSeq++
        val hadSelection = selectedToken != null
        selectedToken = null
        wordCard.visibility = View.GONE
        renderPreviousEnglishSpans()
        renderLiveEnglishSpans()
        if (notifyEnd && hadSelection) {
            onLookupEnd()
        }
    }

    private fun collapseToPill() {
        val lp = params ?: return
        dismissWordCard(notifyEnd = true)
        isCollapsed = true
        subtitleCard.visibility = View.GONE
        wordCard.visibility = View.GONE
        miniPill.visibility = View.VISIBLE

        val (_, screenH) = screenSize()
        lp.width = WindowManager.LayoutParams.WRAP_CONTENT
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.END
        lp.x = dp(10)
        lp.y = lp.y.coerceIn(safeTopY(), (screenH - dp(60)).coerceAtLeast(safeTopY()))
        safeUpdateLayout()
    }

    private fun expandFromPill() {
        val lp = params ?: return
        isCollapsed = false
        miniPill.visibility = View.GONE
        subtitleCard.visibility = View.VISIBLE

        val (screenW, screenH) = screenSize()
        currentWidthPx = resolveWidth(screenW)
        currentCardHeightPx = resolveHeight(screenH)
        applyCardDimensions()

        val maxX = (screenW - currentWidthPx - dp(4)).coerceAtLeast(dp(4))
        val defaultX = ((screenW - currentWidthPx) / 2).coerceAtLeast(dp(4))
        lp.width = currentWidthPx
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = (if (savedPosX >= 0) savedPosX else defaultX).coerceIn(dp(4), maxX)
        lp.y = (if (savedPosY >= 0) savedPosY else lp.y)
            .coerceIn(safeTopY(), (screenH - currentCardHeightPx - dp(12)).coerceAtLeast(safeTopY()))
        safeUpdateLayout()
        renderSubtitle(currentState)
        rootContainer.post { clampOverlayBounds() }
    }

    /** Kéo di chuyển cửa sổ tự do cả 2 chiều X và Y; chạm nhẹ khi popup đang mở sẽ đóng popup. */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachFreeDrag(view: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                    if (moved) {
                        val (screenW, screenH) = screenSize()
                        val maxX = (screenW - lp.width - dp(4)).coerceAtLeast(dp(4))
                        val maxY = (screenH - rootContainer.height - dp(8)).coerceAtLeast(safeTopY())
                        lp.x = (startX + dx).coerceIn(dp(4), maxX)
                        lp.y = (startY + dy).coerceIn(safeTopY(), maxY)
                        safeUpdateLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        savedPosX = lp.x
                        savedPosY = lp.y
                        prefs.edit()
                            .putInt(KEY_POS_X, savedPosX)
                            .putInt(KEY_POS_Y, savedPosY)
                            .apply()
                    } else if (selectedToken != null) {
                        dismissWordCard(notifyEnd = true)
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** Kéo góc ⤡ để chỉnh tự do chiều rộng & chiều cao; chạm đúp để quay về đúng 2/5 màn hình. */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachCornerResize(view: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startW = 0
        var startH = 0
        var moved = false
        var lastTapTimeMs = 0L

        view.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            val (screenW, screenH) = screenSize()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startW = currentWidthPx
                    startH = currentCardHeightPx
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (abs(dx) > touchSlop / 2 || abs(dy) > touchSlop / 2) moved = true
                    if (moved) {
                        val newW = (startW + dx).coerceIn(minWidthPx(), maxWidthPx(screenW))
                        val newH = (startH + dy).coerceIn(minHeightPx(), maxHeightPx(screenH))
                        currentWidthPx = newW
                        currentCardHeightPx = newH

                        lp.width = newW
                        val maxX = (screenW - newW - dp(4)).coerceAtLeast(dp(4))
                        lp.x = lp.x.coerceIn(dp(4), maxX)
                        val maxY = (screenH - newH - dp(12)).coerceAtLeast(safeTopY())
                        lp.y = lp.y.coerceIn(safeTopY(), maxY)

                        applyCardDimensions()
                        safeUpdateLayout()

                        val pctH = ((newH * 100f) / screenH.coerceAtLeast(1)).roundToInt()
                        resizeHintView.text = "Cỡ: ${pxToDp(newW)} × ${pxToDp(newH)} ($pctH% cao)"
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    resizeHintView.text = "Cố định 2/5 • kéo ⤡ đổi cỡ • đúp đặt lại"
                    if (moved) {
                        savedWidthPx = currentWidthPx
                        savedHeightPx = currentCardHeightPx
                        savedPosX = lp.x
                        savedPosY = lp.y
                        prefs.edit()
                            .putInt(KEY_WIDTH_PX, savedWidthPx)
                            .putInt(KEY_HEIGHT_PX_V2, savedHeightPx)
                            .putInt(KEY_POS_X, savedPosX)
                            .putInt(KEY_POS_Y, savedPosY)
                            .apply()
                    } else {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTimeMs <= 360L) {
                            lastTapTimeMs = 0L
                            savedWidthPx = -1
                            savedHeightPx = -1
                            savedPosX = -1
                            prefs.edit()
                                .remove(KEY_WIDTH_PX)
                                .remove(KEY_HEIGHT_PX_V2)
                                .remove(KEY_POS_X)
                                .apply()
                            currentWidthPx = resolveWidth(screenW)
                            currentCardHeightPx = resolveHeight(screenH)
                            lp.width = currentWidthPx
                            lp.x = ((screenW - currentWidthPx) / 2).coerceAtLeast(dp(4))
                            applyCardDimensions()
                            safeUpdateLayout()
                            rootContainer.post { clampOverlayBounds() }
                            Toast.makeText(
                                appContext,
                                "Đã đặt lại chiều cao mặc định 2/5 màn hình",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            lastTapTimeMs = now
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    resizeHintView.text = "Cố định 2/5 • kéo ⤡ đổi cỡ • đúp đặt lại"
                    false
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPillTapAndDrag(view: View) {
        var downRawY = 0f
        var startY = 0
        var moved = false
        view.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = event.rawY
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (abs(dy) > touchSlop) moved = true
                    if (moved) {
                        val (_, screenH) = screenSize()
                        val maxY = (screenH - dp(56)).coerceAtLeast(safeTopY())
                        lp.y = (startY + dy).coerceIn(safeTopY(), maxY)
                        safeUpdateLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expandFromPill()
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachEnglishWordTap(tv: TextView, isFromPreviousLine: Boolean) {
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        tv.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX - downRawX) > touchSlop ||
                        abs(event.rawY - downRawY) > touchSlop
                    ) {
                        moved = true
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val spans = if (isFromPreviousLine) prevWordSpans else liveWordSpans
                        val tapped = findTappedWord(tv, spans, event.x, event.y)
                        if (tapped != null) {
                            handleWordTapped(tapped)
                        } else if (selectedToken != null) {
                            dismissWordCard(notifyEnd = true)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> false
                else -> false
            }
        }
    }

    private fun findTappedWord(
        tv: TextView,
        spans: List<WordSpanRange>,
        rawX: Float,
        rawY: Float
    ): WordSpanRange? {
        val layout = tv.layout ?: return null
        val x = (rawX - tv.totalPaddingLeft + tv.scrollX)
        val y = (rawY - tv.totalPaddingTop + tv.scrollY).toInt()
        if (y < 0 || y > layout.height) return null
        val line = layout.getLineForVertical(y)
        val left = layout.getLineLeft(line)
        val right = layout.getLineRight(line)
        if (x < left - dpF(6f) || x > right + dpF(6f)) return null
        val offset = layout.getOffsetForHorizontal(line, x.coerceIn(left, right))
        return spans.firstOrNull { offset in it.start until it.end }
            ?: spans.firstOrNull { offset == it.end }
    }

    private fun clampOverlayBounds() {
        if (!isShowing || isCollapsed) return
        val lp = params ?: return
        val (screenW, screenH) = screenSize()
        val height = rootContainer.height
        if (height <= 0) return
        val maxX = (screenW - lp.width - dp(4)).coerceAtLeast(dp(4))
        val maxY = (screenH - height - dp(10)).coerceAtLeast(safeTopY())
        val clampedX = lp.x.coerceIn(dp(4), maxX)
        val clampedY = lp.y.coerceIn(safeTopY(), maxY)
        if (clampedX != lp.x || clampedY != lp.y) {
            lp.x = clampedX
            lp.y = clampedY
            safeUpdateLayout()
        }
    }

    private fun safeUpdateLayout() {
        if (!isShowing) return
        val lp = params ?: return
        runCatching { windowManager.updateViewLayout(rootContainer, lp) }
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = appContext.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun safeTopY(): Int {
        val resId = appContext.resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBar = if (resId > 0) appContext.resources.getDimensionPixelSize(resId) else dp(24)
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

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).roundToInt()

    private fun dpF(value: Float): Float =
        value * appContext.resources.displayMetrics.density

    private fun pxToDp(px: Int): Int =
        (px / appContext.resources.displayMetrics.density).roundToInt()

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val PREFS_NAME = "subtap_overlay_prefs"
        private const val KEY_FONT_SIZE = "font_size_sp"
        private const val KEY_OPACITY_LEVEL = "opacity_level"
        private const val KEY_POS_X = "pos_x"
        private const val KEY_POS_Y = "pos_y"
        private const val KEY_WIDTH_PX = "width_px"
        private const val KEY_HEIGHT_PX_V2 = "height_px_v2"
    }
}
