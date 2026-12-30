package com.yourname.subtap.overlay

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

data class BilingualChatItem(
    val id: String,
    val original: String,
    val translated: String,
    val isViToEn: Boolean,
    val isAiSmooth: Boolean = false
)

/**
 * Cửa sổ nổi song ngữ cho Zalo & mọi ứng dụng:
 * - Tự do kéo chỉnh chiều rộng & chiều cao qua góc ⤡ (chạm đúp ⤡ để đặt lại mặc định).
 * - Kéo thanh tiêu đề để di chuyển tự do mọi vị trí X/Y trên màn hình.
 * - Tự động báo tọa độ thật cho bộ OCR bỏ qua vùng bảng dịch khi đã chỉnh cỡ.
 */
class ZaloBilingualOverlayController(
    context: Context,
    private val onSpeakEnglish: (String) -> Unit,
    private val onTogglePause: () -> Unit,
    private val onCloseAndStop: () -> Unit
) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop

    private var fontSizeSp: Float = prefs.getFloat(KEY_FONT_SIZE, 14.5f).coerceIn(12f, 20f)
    private var savedPosX: Int = prefs.getInt(KEY_POS_X, -1)
    private var savedPosY: Int = prefs.getInt(KEY_POS_Y, -1)
    private var savedWidthPx: Int = prefs.getInt(KEY_WIDTH_PX, -1)
    private var savedHeightPx: Int = prefs.getInt(KEY_HEIGHT_PX, -1)

    private var currentWidthPx: Int = 0
    private var currentHeightPx: Int = 0

    private var isShowing = false
    private var isCollapsed = false
    private var isPaused = false
    private var latestItems: List<BilingualChatItem> = emptyList()

    private var params: WindowManager.LayoutParams? = null
    private lateinit var rootContainer: LinearLayout
    private lateinit var mainCard: LinearLayout
    private lateinit var scrollView: ScrollView
    private lateinit var listContainer: LinearLayout
    private lateinit var miniPill: TextView

    private lateinit var statusDotView: TextView
    private lateinit var statusTitleView: TextView
    private lateinit var pauseBtn: TextView
    private lateinit var hintTextView: TextView
    private lateinit var resizeHintView: TextView
    private lateinit var resizeHandleView: TextView

    init {
        buildViews()
    }

    val isVisible: Boolean
        get() = isShowing

    fun show() {
        runOnMain {
            if (!Settings.canDrawOverlays(appContext)) return@runOnMain
            if (isShowing) return@runOnMain

            isCollapsed = false
            val (screenW, screenH) = screenSize()
            currentWidthPx = resolveWidth(screenW)
            currentHeightPx = resolveHeight(screenH)

            val defaultX = ((screenW - currentWidthPx) / 2).coerceAtLeast(dp(4))
            val defaultY = safeTopY() + dp(6)
            val maxX = (screenW - currentWidthPx - dp(4)).coerceAtLeast(dp(4))
            val maxY = (screenH - currentHeightPx - dp(12)).coerceAtLeast(safeTopY())

            val initialX = (if (savedPosX >= 0) savedPosX else defaultX).coerceIn(dp(4), maxX)
            val initialY = (if (savedPosY >= 0) savedPosY else defaultY).coerceIn(safeTopY(), maxY)

            val lp = WindowManager.LayoutParams(
                currentWidthPx,
                currentHeightPx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initialX
                y = initialY
            }

            params = lp
            mainCard.visibility = View.VISIBLE
            miniPill.visibility = View.GONE

            val added = runCatching { windowManager.addView(rootContainer, lp) }.isSuccess
            if (added) {
                isShowing = true
                renderItemsInternal(latestItems)
            }
        }
    }

    fun hide() {
        runOnMain {
            if (!isShowing) return@runOnMain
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
                currentHeightPx = resolveHeight(screenH)
                lp.width = currentWidthPx
                lp.height = currentHeightPx
                lp.gravity = Gravity.TOP or Gravity.START
                val maxX = (screenW - currentWidthPx - dp(4)).coerceAtLeast(dp(4))
                val maxY = (screenH - currentHeightPx - dp(12)).coerceAtLeast(safeTopY())
                lp.x = lp.x.coerceIn(dp(4), maxX)
                lp.y = lp.y.coerceIn(safeTopY(), maxY)
            } else {
                lp.y = lp.y.coerceIn(safeTopY(), (screenH - dp(60)).coerceAtLeast(safeTopY()))
            }
            safeUpdateLayout()
        }
    }

    fun getOverlayBoundsOnScreen(): Rect? {
        if (!isShowing || rootContainer.visibility != View.VISIBLE) return null
        val w = rootContainer.width
        val h = rootContainer.height
        if (w <= 0 || h <= 0) return null
        val loc = IntArray(2)
        rootContainer.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
    }

    fun setPaused(paused: Boolean) {
        runOnMain {
            isPaused = paused
            val dotColor = if (paused) Color.parseColor("#FFE066") else Color.parseColor("#7BE0A8")
            statusDotView.setTextColor(dotColor)
            pauseBtn.text = if (paused) "▶" else "⏸"
            pauseBtn.setTextColor(if (paused) Color.parseColor("#FFE066") else Color.WHITE)
            miniPill.text = if (paused) "● Song Ngữ (giữ)" else "● Song Ngữ"
            miniPill.setTextColor(dotColor)
        }
    }

    fun renderItems(items: List<BilingualChatItem>) {
        runOnMain {
            latestItems = items
            if (!isShowing) return@runOnMain
            renderItemsInternal(items)
        }
    }

    private fun renderItemsInternal(items: List<BilingualChatItem>) {
        listContainer.removeAllViews()

        if (items.isEmpty()) {
            hintTextView.visibility = View.VISIBLE
            scrollView.visibility = View.GONE
            return
        }

        hintTextView.visibility = View.GONE
        scrollView.visibility = View.VISIBLE

        items.forEachIndexed { idx, item ->
            val itemBox = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = roundedBox(
                    fillColor = Color.argb(218, 26, 33, 47),
                    radiusDp = 10f,
                    strokeColor = Color.parseColor("#384359")
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(6)
                }
            }

            val origView = TextView(appContext).apply {
                text = if (item.isViToEn) "🇻🇳 ${item.original}" else "🇬🇧 ${item.original}"
                setTextColor(Color.parseColor("#B8C4D8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, (fontSizeSp - 1.5f).coerceAtLeast(11.5f))
                setLineSpacing(dpF(1f), 1.05f)
            }

            val transView = TextView(appContext).apply {
                text = if (item.isViToEn) "🇬🇧 ${item.translated}" else "🇻🇳 ${item.translated}"
                setTextColor(if (item.isViToEn) Color.parseColor("#FFE066") else Color.parseColor("#8CF0BA"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
                typeface = Typeface.DEFAULT_BOLD
                setLineSpacing(dpF(1f), 1.05f)
                setPadding(0, dp(3), 0, dp(4))
            }

            val actionRow = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val modeTag = TextView(appContext).apply {
                text = if (item.isAiSmooth) "✨ AI mượt" else "Offline"
                setTextColor(if (item.isAiSmooth) Color.parseColor("#9EC5FE") else Color.parseColor("#6E7B91"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val englishText = if (item.isViToEn) item.translated else item.original
            val speakChip = TextView(appContext).apply {
                text = "🔊 Nghe"
                setTextColor(Color.parseColor("#9EC5FE"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = roundedBox(Color.parseColor("#242D40"), 6f)
                setOnClickListener {
                    if (englishText.isNotBlank()) onSpeakEnglish(englishText)
                }
            }

            val copyChip = TextView(appContext).apply {
                text = "📋 Sao chép"
                setTextColor(Color.parseColor("#7BE0A8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = roundedBox(Color.parseColor("#1D342A"), 6f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(6)
                }
                setOnClickListener {
                    if (item.translated.isNotBlank()) {
                        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SubTap", item.translated))
                        Toast.makeText(appContext, "Đã sao chép bản dịch", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            actionRow.addView(modeTag)
            actionRow.addView(speakChip)
            actionRow.addView(copyChip)

            itemBox.addView(origView)
            itemBox.addView(transView)
            itemBox.addView(actionRow)
            listContainer.addView(itemBox)
        }

        if (!isPaused) {
            scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildViews() {
        rootContainer = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        mainCard = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(5))
            background = roundedBox(
                fillColor = Color.argb(232, 14, 18, 27),
                radiusDp = 14f,
                strokeColor = Color.parseColor("#47546E")
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }

        val headerRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val dragHandle = LinearLayout(appContext).apply {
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

        statusTitleView = TextView(appContext).apply {
            text = " Song Ngữ 2 Chiều"
            setTextColor(Color.parseColor("#E3E9F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        dragHandle.addView(statusDotView)
        dragHandle.addView(statusTitleView)
        attachFreeDrag(dragHandle)

        val fontDownBtn = makeHeaderButton("A-") {
            fontSizeSp = (fontSizeSp - 1.5f).coerceAtLeast(12f)
            prefs.edit().putFloat(KEY_FONT_SIZE, fontSizeSp).apply()
            renderItemsInternal(latestItems)
        }

        val fontUpBtn = makeHeaderButton("A+") {
            fontSizeSp = (fontSizeSp + 1.5f).coerceAtMost(20f)
            prefs.edit().putFloat(KEY_FONT_SIZE, fontSizeSp).apply()
            renderItemsInternal(latestItems)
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

        headerRow.addView(dragHandle)
        headerRow.addView(fontDownBtn)
        headerRow.addView(fontUpBtn)
        headerRow.addView(pauseBtn)
        headerRow.addView(collapseBtn)
        headerRow.addView(closeBtn)

        // Vùng nội dung giữa tự co giãn theo chiều cao cửa sổ
        val bodyContainer = FrameLayout(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        hintTextView = TextView(appContext).apply {
            text = "Mở Zalo, Facebook, TikTok... hệ thống sẽ tự nhận diện câu đầy đủ và dịch 2 chiều Việt ⇄ Anh."
            setTextColor(Color.parseColor("#A7B4C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        listContainer = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        scrollView = ScrollView(appContext).apply {
            isVerticalScrollBarEnabled = true
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addView(listContainer)
        }

        bodyContainer.addView(hintTextView)
        bodyContainer.addView(scrollView)

        // Thanh chân cửa sổ chứa tay cầm kéo chỉnh kích thước ⤡
        val footerRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        resizeHintView = TextView(appContext).apply {
            text = "Kéo ⤡ đổi cỡ • đúp để đặt lại"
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

        mainCard.addView(headerRow)
        mainCard.addView(bodyContainer)
        mainCard.addView(footerRow)

        miniPill = TextView(appContext).apply {
            text = "● Song Ngữ"
            setTextColor(Color.parseColor("#7BE0A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedBox(
                fillColor = Color.argb(232, 16, 20, 29),
                radiusDp = 20f,
                strokeColor = Color.parseColor("#4A556E")
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        attachPillTapAndDrag(miniPill)

        rootContainer.addView(mainCard)
        rootContainer.addView(miniPill)
    }

    private fun resolveWidth(screenW: Int): Int {
        val minW = minWidthPx()
        val maxW = maxWidthPx(screenW)
        val defaultW = (screenW - dp(18)).coerceIn(minW, maxW)
        return if (savedWidthPx > 0) savedWidthPx.coerceIn(minW, maxW) else defaultW
    }

    private fun resolveHeight(screenH: Int): Int {
        val minH = minHeightPx()
        val maxH = maxHeightPx(screenH)
        val defaultH = (screenH * 0.36f).roundToInt().coerceIn(minH, maxH)
        return if (savedHeightPx > 0) savedHeightPx.coerceIn(minH, maxH) else defaultH
    }

    private fun minWidthPx(): Int = dp(235)
    private fun maxWidthPx(screenW: Int): Int = (screenW - dp(8)).coerceAtLeast(minWidthPx())
    private fun minHeightPx(): Int = dp(150)
    private fun maxHeightPx(screenH: Int): Int =
        (screenH * 0.80f).roundToInt().coerceAtLeast(minHeightPx())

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

    private fun collapseToPill() {
        val lp = params ?: return
        isCollapsed = true
        mainCard.visibility = View.GONE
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
        mainCard.visibility = View.VISIBLE

        val (screenW, screenH) = screenSize()
        currentWidthPx = resolveWidth(screenW)
        currentHeightPx = resolveHeight(screenH)

        val maxX = (screenW - currentWidthPx - dp(4)).coerceAtLeast(dp(4))
        val maxY = (screenH - currentHeightPx - dp(12)).coerceAtLeast(safeTopY())
        val defaultX = ((screenW - currentWidthPx) / 2).coerceAtLeast(dp(4))

        lp.width = currentWidthPx
        lp.height = currentHeightPx
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = (if (savedPosX >= 0) savedPosX else defaultX).coerceIn(dp(4), maxX)
        lp.y = (if (savedPosY >= 0) savedPosY else lp.y).coerceIn(safeTopY(), maxY)
        safeUpdateLayout()
        renderItemsInternal(latestItems)
    }

    /** Kéo di chuyển cửa sổ tự do cả 2 chiều X và Y. */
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
                        val maxY = (screenH - lp.height - dp(8)).coerceAtLeast(safeTopY())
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
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** Kéo góc ⤡ để chỉnh tự do chiều rộng & chiều cao; chạm đúp để đặt lại kích thước mặc định. */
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
                    startH = currentHeightPx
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
                        currentHeightPx = newH

                        lp.width = newW
                        lp.height = newH
                        val maxX = (screenW - newW - dp(4)).coerceAtLeast(dp(4))
                        val maxY = (screenH - newH - dp(12)).coerceAtLeast(safeTopY())
                        lp.x = lp.x.coerceIn(dp(4), maxX)
                        lp.y = lp.y.coerceIn(safeTopY(), maxY)

                        safeUpdateLayout()

                        val pctH = ((newH * 100f) / screenH.coerceAtLeast(1)).roundToInt()
                        resizeHintView.text = "Cỡ: ${pxToDp(newW)} × ${pxToDp(newH)} ($pctH% cao)"
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    resizeHintView.text = "Kéo ⤡ đổi cỡ • đúp để đặt lại"
                    if (moved) {
                        savedWidthPx = currentWidthPx
                        savedHeightPx = currentHeightPx
                        savedPosX = lp.x
                        savedPosY = lp.y
                        prefs.edit()
                            .putInt(KEY_WIDTH_PX, savedWidthPx)
                            .putInt(KEY_HEIGHT_PX, savedHeightPx)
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
                                .remove(KEY_HEIGHT_PX)
                                .remove(KEY_POS_X)
                                .apply()
                            currentWidthPx = resolveWidth(screenW)
                            currentHeightPx = resolveHeight(screenH)
                            lp.width = currentWidthPx
                            lp.height = currentHeightPx
                            lp.x = ((screenW - currentWidthPx) / 2).coerceAtLeast(dp(4))
                            val maxY = (screenH - currentHeightPx - dp(12)).coerceAtLeast(safeTopY())
                            lp.y = lp.y.coerceIn(safeTopY(), maxY)
                            safeUpdateLayout()
                            Toast.makeText(appContext, "Đã đặt lại kích thước mặc định", Toast.LENGTH_SHORT).show()
                        } else {
                            lastTapTimeMs = now
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    resizeHintView.text = "Kéo ⤡ đổi cỡ • đúp để đặt lại"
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
                    if (!moved) expandFromPill()
                    true
                }
                else -> false
            }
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
        return statusBar + dp(4)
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
        private const val PREFS_NAME = "subtap_zalo_overlay_prefs"
        private const val KEY_FONT_SIZE = "zalo_font_size_sp"
        private const val KEY_POS_X = "zalo_pos_x"
        private const val KEY_POS_Y = "zalo_pos_y"
        private const val KEY_WIDTH_PX = "zalo_width_px"
        private const val KEY_HEIGHT_PX = "zalo_height_px"
    }
}
