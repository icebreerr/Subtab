package com.yourname.subtap.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yourname.subtap.data.SavedVocabItem
import com.yourname.subtap.data.SharedWordDictionary
import com.yourname.subtap.data.VocabRepository
import com.yourname.subtap.engine.ModelStatus
import com.yourname.subtap.engine.OfflineEnViTranslator
import java.util.Locale

/**
 * Hộp thoại dịch nhanh khi người dùng bôi đen chữ trên Zalo/Facebook rồi chọn "Dịch SubTap"
 * hoặc bấm Chia sẻ -> Dịch SubTap. Chuẩn 100% dấu tiếng Việt, không cần quyền Trợ năng.
 */
class QuickTranslateActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VocabRepository.init(applicationContext)

        val incomingText = when (intent?.action) {
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }?.trim().orEmpty()

        if (incomingText.isBlank()) {
            finish()
            return
        }

        setContent {
            MaterialTheme {
                QuickTranslateDialog(
                    sourceText = incomingText,
                    onClose = { finish() }
                )
            }
        }
    }
}

@Composable
private fun QuickTranslateDialog(
    sourceText: String,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val translator = remember { OfflineEnViTranslator() }
    val modelStatus by translator.modelStatus.collectAsState()
    val savedVocab by VocabRepository.items.collectAsState()

    val isVietnamese = remember(sourceText) { detectVietnameseQuick(sourceText) }
    val wordCount = remember(sourceText) {
        sourceText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.size
    }
    val isSingleEnglishWord = !isVietnamese && wordCount == 1
    val lookupKey = remember(sourceText) { SharedWordDictionary.cleanLookupKey(sourceText) }
    val dictEntry = remember(lookupKey, isSingleEnglishWord) {
        if (isSingleEnglishWord) SharedWordDictionary.lookupWord(lookupKey) else null
    }

    var translatedText by remember { mutableStateOf(dictEntry?.meaning.orEmpty()) }
    var isLoading by remember { mutableStateOf(dictEntry == null) }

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
        }
    }

    DisposableEffect(translator) {
        onDispose { translator.close() }
    }

    LaunchedEffect(sourceText) {
        if (dictEntry != null) {
            translatedText = dictEntry.meaning
            isLoading = false
            return@LaunchedEffect
        }
        isLoading = true
        translator.ensureModelDownloaded()
        val result = if (isVietnamese) {
            translator.translateViToEn(sourceText)
        } else {
            translator.translate(if (isSingleEnglishWord) lookupKey.ifBlank { sourceText } else sourceText)
        }
        translatedText = result
        isLoading = false
    }

    val isSaved = remember(savedVocab, lookupKey) {
        isSingleEnglishWord && savedVocab.any { it.id == lookupKey }
    }

    val englishToSpeak = if (isVietnamese) translatedText else (dictEntry?.word ?: sourceText)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x77000000))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onClose() }
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { },
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1A202D)),
            border = BorderStroke(1.dp, Color(0xFF3E4B64)),
            elevation = CardDefaults.cardElevation(defaultElevation = 10.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = when {
                            isVietnamese -> "🇻🇳 → 🇬🇧  SubTap Song Ngữ (Việt → Anh)"
                            isSingleEnglishWord -> "🇬🇧 → 🇻🇳  SubTap Tra Từ (Anh → Việt)"
                            else -> "🇬🇧 → 🇻🇳  SubTap Dịch Câu (Anh → Việt)"
                        },
                        color = if (isVietnamese) Color(0xFF7BE0A8) else Color(0xFF9EC5FE),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    TextButton(
                        onClick = onClose,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text("✕", color = Color(0xFFAAB4C4), fontSize = 15.sp)
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = if (isVietnamese) "🇻🇳 $sourceText" else "🇬🇧 ${dictEntry?.word ?: sourceText}",
                    color = Color(0xFFC8D3E4),
                    fontSize = 14.sp
                )

                if (dictEntry != null) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${dictEntry.ipa}  •  ${dictEntry.partOfSpeech}",
                        color = Color(0xFF94A1B5),
                        fontSize = 12.sp,
                        fontStyle = FontStyle.Italic
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                if (isLoading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFFFFE066)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (modelStatus is ModelStatus.Downloading) {
                                "Đang tải gói dịch offline Anh ⇄ Việt..."
                            } else {
                                "Đang dịch..."
                            },
                            color = Color(0xFFD5DCE6),
                            fontSize = 14.sp
                        )
                    }
                } else if (translatedText.isNotBlank()) {
                    Text(
                        text = if (isVietnamese) "🇬🇧 $translatedText" else "🇻🇳 $translatedText",
                        color = Color(0xFFFFE066),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                } else {
                    Text(
                        text = "Chưa dịch được. Hãy mở ứng dụng SubTap để đảm bảo gói dịch Anh ⇄ Việt đã tải xong.",
                        color = Color(0xFFFF9B9B),
                        fontSize = 13.sp
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            if (isTtsReady && englishToSpeak.isNotBlank()) {
                                ttsRef.value?.speak(
                                    englishToSpeak,
                                    TextToSpeech.QUEUE_FLUSH,
                                    null,
                                    "subtap_quick_tts"
                                )
                            }
                        },
                        enabled = isTtsReady && englishToSpeak.isNotBlank(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF283144))
                    ) {
                        Text(
                            text = "🔊 Nghe",
                            color = if (isTtsReady && englishToSpeak.isNotBlank()) Color(0xFF9EC5FE) else Color(0xFF7D8798),
                            fontSize = 12.sp
                        )
                    }

                    if (isSingleEnglishWord && translatedText.isNotBlank()) {
                        TextButton(
                            onClick = {
                                VocabRepository.toggleSave(
                                    context,
                                    SavedVocabItem(
                                        id = lookupKey,
                                        word = dictEntry?.word ?: lookupKey,
                                        ipa = dictEntry?.ipa.orEmpty(),
                                        partOfSpeech = dictEntry?.partOfSpeech.orEmpty(),
                                        meaning = translatedText
                                    )
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSaved) Color(0xFF1D382B) else Color(0xFF283144))
                        ) {
                            Text(
                                text = if (isSaved) "✓ Đã lưu" else "⭐ Lưu sổ từ",
                                color = if (isSaved) Color(0xFF7BE0A8) else Color(0xFFFFE066),
                                fontSize = 12.sp
                            )
                        }
                    }

                    if (translatedText.isNotBlank()) {
                        TextButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("SubTap", translatedText))
                                Toast.makeText(context, "Đã sao chép bản dịch", Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF1D342A))
                        ) {
                            Text("📋 Sao chép", color = Color(0xFF7BE0A8), fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

private fun detectVietnameseQuick(text: String): Boolean {
    val viRegex = Regex(
        "[ăâđêôơưàáảãạằắẳẵặầấẩẫậèéẻẽẹềếểễệìíỉĩịòóỏõọồốổỗộờớởỡợùúủũụừứửữựỳýỷỹỵ" +
            "ĂÂĐÊÔƠƯÀÁẢÃẠẰẮẲẴẶẦẤẨẪẬÈÉẺẼẸỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌỒỐỔỖỘỜỚỞỠỢÙÚỦŨỤỪỨỬỮỰỲÝỶỸỴ]"
    )
    if (viRegex.containsMatchIn(text)) return true
    val unaccented = setOf(
        "khong", "duoc", "nguoi", "nhung", "chao", "truoc", "giup", "chuyen",
        "muon", "biet", "nhieu", "thuong", "ngay", "chua", "khac", "phai",
        "thich", "binh", "luan", "nhan", "dang", "viet", "cung", "vay",
        "roi", "nhe", "nha", "cam", "moi", "nhanh", "qua", "the"
    )
    val hits = text.lowercase().split(Regex("[^a-z]+")).count { it in unaccented }
    return hits >= 2
}
