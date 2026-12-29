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
import android.widget.TextView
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
 * Cửa sổ phụ đề nổi nhẹ (Native View trên WindowManager):
 * - Hiển thị câu tiếng Anh vừa nghe trước đó (màu xám sáng dịu) + câu đang nghe trực tiếp.
 * - Chạm từng từ (ở cả câu trước lẫn câu hiện tại) để tra nghĩa, nghe phát âm và lưu vào sổ từ vựng.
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

    private var fontSizeSp: Float = prefs.getFloat(KEY_FONT_SIZE, 17f).coerceIn(13f, 23f)
    private var opacityLevel: Int = prefs.getInt(KEY_OPACITY_LEVEL, 0).coerceIn(0, 2)
    private var savedPosY: Int = prefs.getInt(KEY_POS_Y, -1)

    private var isShowing = false
    private var isCollapsed = false
    private var currentState = LiveSubtitleState()
    private var renderedPrevEnglish = ""
    private var renderedStable = ""
    private var renderedTail = ""
    private var wordSpans: List<WordSpanRange> = emptyList()
    private var selectedToken: WordSpanRange? = null
    private var activeLookupSeq = 0L

    private var currentPopupWord = ""
    private var currentPopupIpa = ""
    private var currentPopupPos = ""
    private var currentPopupMeaning = ""
    private var currentPopupExample = ""

    private var params: WindowManager.LayoutParams? = null
    private lateinit var rootContainer: LinearLayout
    private lateinit var subtitleCard: LinearLayout
    private lateinit var wordCard: LinearLayout
    private lateinit var miniPill: TextView

    private lateinit var statusDotView: TextView
    private lateinit var statusLabelView: TextView
    private lateinit var opacityBtn: TextView
    private lateinit var pauseBtn: TextView
    private lateinit var frozenHintView: TextView
    private lateinit var englishTextView: TextView
    private lateinit var vietnameseTextView: TextView

    private lateinit var wordTitleView: TextView
    private lateinit var wordSpeakBtn: TextView
    private lateinit var wordSaveBtn: TextView
    private lateinit var wordMetaView: TextView
    private lateinit var wordSourceView: TextView
    private lateinit var wordMeaningView: TextView

    init {
        buildViews()
    }

    val isVisible: Boolean
        get() = isShowing

    fun show() {
        runOnMain {
            if (!Settings.canDrawOverlays(appContext)) return@runOnMain
            if (isShowing) {
                renderSubtitle(currentState)
                return@runOnMain
            }

            isCollapsed = false
            val (screenW, screenH) = screenSize()
            val initialY = if (savedPosY >= 0) savedPosY else (screenH * 0.58f).roundToInt()
            val lp = WindowManager.LayoutParams(
                expandedWidth(screenW),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = initialY.coerceIn(safeTopY(), (screenH - dp(96)).coerceAtLeast(safeTopY()))
            }

            params = lp
            applyBackgroundAndTypography()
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
                lp.width = expandedWidth(screenW)
                lp.x = 0
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            }
            lp.y = lp.y.coerceIn(safeTopY(), (screenH - dp(80)).coerceAtLeast(safeTopY()))
            safeUpdateLayout()
            rootContainer.post { clampOverlayY() }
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

            frozenHintView.visibility = if (isFrozen) View.VISIBLE else View.GONE
            frozenHintView.text = when {
                state.isFrozenForLookup -> "⏸ Đang giữ câu để tra từ"
                state.isManuallyPaused -> "⏸ Đang tạm dừng phụ đề"
                else -> ""
            }

            // Khi thẻ dịch từ đang mở thì không vẽ đè 2 câu tiếng Anh để tránh lệch từ đang chọn
            if (selectedToken == null) {
                renderedPrevEnglish = state.previousLine?.english.orEmpty()
                renderedStable = state.stableEnglish
                renderedTail = state.liveTailEnglish
                renderEnglishSpans()
            }

            val viText = when {
                state.vietnameseDraft.isNotBlank() -> state.vietnameseDraft
                state.fullEnglishText.isBlank() -> "Mở video hoặc livestream tiếng Anh để bắt đầu dịch..."
                else -> "Đang dịch..."
            }
            vietnameseTextView.text = viText
            vietnameseTextView.setTextColor(
                when {
                    state.vietnameseDraft.isBlank() -> Color.parseColor("#9AA4B2")
                    !state.isTranslationFinal -> Color.parseColor("#BCC7D9")
                    else -> Color.parseColor("#EEF2F7")
                }
            )
            rootContainer.post { clampOverlayY() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildViews() {
        rootContainer = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // --- Thẻ dịch từng từ nổi ngay trên/dưới phụ đề ---
        wordCard = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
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

        // --- Hộp phụ đề chính ---
        subtitleCard = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(10), dp(6), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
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
            setPadding(dp(2), dp(2), dp(6), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        statusDotView = TextView(appContext).apply {
            text = "●"
            setTextColor(Color.parseColor("#7BE0A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }

        statusLabelView = TextView(appContext).apply {
            text = " SubTap"
            setTextColor(Color.parseColor("#DCE3EE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }

        dragHandleArea.addView(statusDotView)
        dragHandleArea.addView(statusLabelView)
        attachVerticalDrag(dragHandleArea)

        val fontDownBtn = makeHeaderButton("A-") {
            fontSizeSp = (fontSizeSp - 2f).coerceAtLeast(13f)
            prefs.edit().putFloat(KEY_FONT_SIZE, fontSizeSp).apply()
            applyBackgroundAndTypography()
            rootContainer.post { clampOverlayY() }
        }

        val fontUpBtn = makeHeaderButton("A+") {
            fontSizeSp = (fontSizeSp + 2f).coerceAtMost(23f)
            prefs.edit().putFloat(KEY_FONT_SIZE, fontSizeSp).apply()
            applyBackgroundAndTypography()
            rootContainer.post { clampOverlayY() }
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

        frozenHintView = TextView(appContext).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#FFE066"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = roundedBox(Color.parseColor("#33FFE066"), 10f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
        }

        englishTextView = TextView(appContext).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.WHITE)
            setLineSpacing(dpF(2f), 1.06f)
            setPadding(dp(4), dp(2), dp(4), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        attachEnglishWordTapAndDrag(englishTextView)

        vietnameseTextView = TextView(appContext).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor("#EEF2F7"))
            setLineSpacing(dpF(1f), 1.05f)
            setPadding(dp(4), dp(2), dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        attachVerticalDrag(vietnameseTextView)

        subtitleCard.addView(headerRow)
        subtitleCard.addView(frozenHintView)
        subtitleCard.addView(englishTextView)
        subtitleCard.addView(vietnameseTextView)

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
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = roundedBox(Color.parseColor("#2AFFFFFF"), 6f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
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

        englishTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
        vietnameseTextView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (fontSizeSp - 2.5f).coerceAtLeast(11.5f)
        )
    }

    private fun renderEnglishSpans() {
        val prevTokens = SharedWordDictionary.tokenizeSentence(renderedPrevEnglish)
        val stableTokens = SharedWordDictionary.tokenizeSentence(renderedStable)
        val tailTokens = SharedWordDictionary.tokenizeSentence(renderedTail)
        if (prevTokens.isEmpty() && stableTokens.isEmpty() && tailTokens.isEmpty()) {
            wordSpans = emptyList()
            englishTextView.text = "Đang lắng nghe giọng nói tiếng Anh..."
            englishTextView.setTextColor(Color.parseColor("#AAB4C4"))
            return
        }

        val builder = SpannableStringBuilder()
        val spans = mutableListOf<WordSpanRange>()
        val selected = selectedToken

        fun appendTokens(
            tokens: List<com.yourname.subtap.data.WordToken>,
            defaultColor: Int,
            fromPreviousLine: Boolean
        ) {
            for (token in tokens) {
                if (builder.isNotEmpty() && builder[builder.length - 1] != '\n') {
                    builder.append(' ')
                }
                val start = builder.length
                builder.append(token.display)
                val end = builder.length
                val isSelected = selected != null &&
                    selected.start == start &&
                    selected.end == end &&
                    selected.lookupKey == token.lookupKey

                val fgColor = if (isSelected) Color.parseColor("#FFE066") else defaultColor
                builder.setSpan(
                    ForegroundColorSpan(fgColor),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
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
                        isFromPreviousLine = fromPreviousLine
                    )
                )
            }
        }

        if (prevTokens.isNotEmpty()) {
            appendTokens(
                tokens = prevTokens,
                defaultColor = Color.parseColor("#A7B4C8"),
                fromPreviousLine = true
            )
            if (stableTokens.isNotEmpty() || tailTokens.isNotEmpty()) {
                builder.append('\n')
            }
        }

        appendTokens(
            tokens = stableTokens,
            defaultColor = Color.WHITE,
            fromPreviousLine = false
        )
        appendTokens(
            tokens = tailTokens,
            defaultColor = Color.parseColor("#9EC5FE"),
            fromPreviousLine = false
        )

        wordSpans = spans
        englishTextView.text = builder
    }

    private fun handleWordTapped(range: WordSpanRange) {
        if (range.lookupKey.isBlank()) return
        val current = selectedToken
        if (current != null &&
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
        renderEnglishSpans()
        positionAndShowWordCard(range)
    }

    private fun positionAndShowWordCard(range: WordSpanRange) {
        val lp = params ?: return
        val (_, screenH) = screenSize()
        val placeAbove = lp.y >= (screenH * 0.35f)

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
                    rootContainer.post { clampOverlayY() }
                }
            }
        }

        wordCard.visibility = View.VISIBLE
        rootContainer.post { clampOverlayY() }
    }

    private fun dismissWordCard(notifyEnd: Boolean) {
        activeLookupSeq++
        val hadSelection = selectedToken != null
        selectedToken = null
        wordCard.visibility = View.GONE
        renderEnglishSpans()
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
        lp.width = expandedWidth(screenW)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.x = 0
        lp.y = (if (savedPosY >= 0) savedPosY else lp.y)
            .coerceIn(safeTopY(), (screenH - dp(96)).coerceAtLeast(safeTopY()))
        safeUpdateLayout()
        renderSubtitle(currentState)
        rootContainer.post { clampOverlayY() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachVerticalDrag(view: View) {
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
                        val maxY = (screenH - rootContainer.height - dp(8)).coerceAtLeast(safeTopY())
                        lp.y = (startY + dy).coerceIn(safeTopY(), maxY)
                        safeUpdateLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        savedPosY = lp.y
                        prefs.edit().putInt(KEY_POS_Y, savedPosY).apply()
                    }
                    true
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
    private fun attachEnglishWordTapAndDrag(tv: TextView) {
        var downRawX = 0f
        var downRawY = 0f
        var startY = 0
        var moved = false
        tv.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dy) > touchSlop || abs(dx) > touchSlop) moved = true
                    if (moved) {
                        val (_, screenH) = screenSize()
                        val maxY = (screenH - rootContainer.height - dp(8)).coerceAtLeast(safeTopY())
                        lp.y = (startY + dy.roundToInt()).coerceIn(safeTopY(), maxY)
                        safeUpdateLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        savedPosY = lp.y
                        prefs.edit().putInt(KEY_POS_Y, savedPosY).apply()
                    } else {
                        val tapped = findTappedWord(tv, event.x, event.y)
                        if (tapped != null) {
                            handleWordTapped(tapped)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun findTappedWord(tv: TextView, rawX: Float, rawY: Float): WordSpanRange? {
        val layout = tv.layout ?: return null
        val x = (rawX - tv.totalPaddingLeft + tv.scrollX)
        val y = (rawY - tv.totalPaddingTop + tv.scrollY).toInt()
        if (y < 0 || y > layout.height) return null
        val line = layout.getLineForVertical(y)
        val left = layout.getLineLeft(line)
        val right = layout.getLineRight(line)
        if (x < left - dpF(6f) || x > right + dpF(6f)) return null
        val offset = layout.getOffsetForHorizontal(line, x.coerceIn(left, right))
        return wordSpans.firstOrNull { offset in it.start until it.end }
            ?: wordSpans.firstOrNull { offset == it.end }
    }

    private fun clampOverlayY() {
        if (!isShowing) return
        val lp = params ?: return
        val (_, screenH) = screenSize()
        val height = rootContainer.height
        if (height <= 0) return
        val maxY = (screenH - height - dp(12)).coerceAtLeast(safeTopY())
        val clamped = lp.y.coerceIn(safeTopY(), maxY)
        if (clamped != lp.y) {
            lp.y = clamped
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

    private fun expandedWidth(screenW: Int): Int =
        (screenW - dp(20)).coerceAtLeast(dp(260))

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
        private const val KEY_POS_Y = "pos_y"
    }
}
