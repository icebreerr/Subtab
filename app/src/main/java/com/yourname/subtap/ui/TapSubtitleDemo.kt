package com.yourname.subtap.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

/** Cấu trúc một mục từ — Chặng 2 sẽ nạp trực tiếp từ SQLite thay cho dữ liệu mẫu. */
data class WordEntry(
    val word: String,
    val ipa: String,
    val partOfSpeech: String,
    val meaning: String
)

/** Một từ trên dòng phụ đề: display giữ nguyên dấu câu, lookupKey dùng để tra cứu. */
data class WordToken(
    val display: String,
    val lookupKey: String
)

private val demoDictionary = mapOf(
    "i" to WordEntry("I", "/aɪ/", "pron.", "tôi, mình"),
    "can't" to WordEntry("can't", "/kænt/", "modal v.", "không thể (viết tắt của cannot)"),
    "believe" to WordEntry("believe", "/bɪˈliːv/", "v.", "tin tưởng, cho rằng"),
    "it's" to WordEntry("it's", "/ɪts/", "contr.", "nó là / nó đang (it is, it has)"),
    "already" to WordEntry("already", "/ɔːlˈredi/", "adv.", "đã, rồi"),
    "work" to WordEntry("work", "/wɜːrk/", "v.", "hoạt động, làm việc"),
    "really" to WordEntry("really", "/ˈrɪəli/", "adv.", "thực sự"),
    "smoothly" to WordEntry("smoothly", "/ˈsmuːðli/", "adv.", "một cách mượt mà, trơn tru")
)

/** Tách câu thành các từ, loại dấu câu ở hai đầu nhưng giữ lại dấu nháy đơn trong từ rút gọn. */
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

/** Tra từ đơn giản kèm thử rút đuôi cơ bản (ví dụ: working -> work). */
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

/**
 * Định vị popup ngay phía trên từ được chạm.
 * Nếu sát mép trên màn hình thì tự lật xuống dưới và kẹp trong biên ngang.
 */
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
    val sampleEnglish = "I can't believe it's already working, really smoothly!"
    val sampleVietnamese = "Tôi không thể tin là nó đã chạy mượt đến vậy!"

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF10131A)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Thử chạm vào bất kỳ từ tiếng Anh nào bên dưới",
                color = Color(0xFF9AA4B2),
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(modifier = Modifier.height(16.dp))
            InteractiveSubtitleBox(
                englishSentence = sampleEnglish,
                vietnameseTranslation = sampleVietnamese
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InteractiveSubtitleBox(
    englishSentence: String,
    vietnameseTranslation: String,
    modifier: Modifier = Modifier
) {
    val tokens = remember(englishSentence) { tokenizeSentence(englishSentence) }
    var selectedIndex by remember(englishSentence) { mutableStateOf<Int?>(null) }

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
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            tokens.forEachIndexed { index, token ->
                val isSelected = selectedIndex == index
                val isClickable = token.lookupKey.isNotEmpty()

                Box {
                    Text(
                        text = token.display,
                        color = if (isSelected) Color(0xFFFFE066) else Color.White,
                        fontSize = 18.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (isSelected) Color(0x44FFE066) else Color.Transparent
                            )
                            .clickable(enabled = isClickable) {
                                selectedIndex = if (isSelected) null else index
                            }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )

                    if (isSelected) {
                        val entry = lookupDemoWord(token.lookupKey, demoDictionary)
                        Popup(
                            popupPositionProvider = positionProvider,
                            onDismissRequest = { selectedIndex = null },
                            properties = PopupProperties(focusable = true)
                        ) {
                            WordTranslationPopupCard(
                                queryWord = token.lookupKey,
                                entry = entry,
                                onDismiss = { selectedIndex = null }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = vietnameseTranslation,
            color = Color(0xFFD5DCE6),
            fontSize = 15.sp
        )
    }
}

@Composable
private fun WordTranslationPopupCard(
    queryWord: String,
    entry: WordEntry?,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier.widthIn(min = 210.dp, max = 290.dp),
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
                    fontWeight = FontWeight.Bold
                )
                TextButton(onClick = onDismiss) {
                    Text(text = "Đóng", color = Color(0xFF9AA4B2), fontSize = 12.sp)
                }
            }

            if (entry != null) {
                Text(
                    text = "${entry.ipa}  •  ${entry.partOfSpeech}",
                    color = Color(0xFFAAB4C4),
                    fontSize = 13.sp,
                    fontStyle = FontStyle.Italic
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = entry.meaning,
                    color = Color.White,
                    fontSize = 15.sp
                )
            } else {
                Text(
                    text = "Chưa có trong dữ liệu mẫu. Chặng 2 sẽ tự gọi ML Kit để dịch từ này.",
                    color = Color(0xFFD5DCE6),
                    fontSize = 13.sp
                )
            }
        }
    }
}
