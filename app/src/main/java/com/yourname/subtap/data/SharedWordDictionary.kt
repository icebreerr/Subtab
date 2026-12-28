package com.yourname.subtap.data

data class WordEntry(
    val word: String,
    val ipa: String,
    val partOfSpeech: String,
    val meaning: String
)

data class WordToken(
    val display: String,
    val lookupKey: String
)

/**
 * Từ điển và bộ tách/rút gốc từ dùng chung cho cả màn hình chính và cửa sổ nổi.
 * (Chặng sau có thể nạp trực tiếp từ SQLite hàng chục nghìn từ mà không cần đổi UI.)
 */
object SharedWordDictionary {
    private val whitespaceRegex = Regex("\\s+")

    private val keepApostropheS = setOf(
        "it's", "that's", "what's", "who's", "he's", "she's",
        "there's", "here's", "let's", "where's", "when's", "how's",
        "everyone's", "everybody's", "someone's"
    )

    private val entries: Map<String, WordEntry> = mapOf(
        "i" to WordEntry("I", "/aɪ/", "pron.", "tôi, mình"),
        "you" to WordEntry("you", "/juː/", "pron.", "bạn, các bạn"),
        "can't" to WordEntry("can't", "/kænt/", "modal v.", "không thể (cannot)"),
        "don't" to WordEntry("don't", "/doʊnt/", "aux.", "không (do not)"),
        "i'm" to WordEntry("I'm", "/aɪm/", "contr.", "tôi là / tôi đang (I am)"),
        "you're" to WordEntry("you're", "/jʊr/", "contr.", "bạn là / bạn đang (you are)"),
        "it's" to WordEntry("it's", "/ɪts/", "contr.", "nó là / nó đang (it is, it has)"),
        "what's" to WordEntry("what's", "/wɑːts/", "contr.", "cái gì / có chuyện gì (what is)"),
        "that's" to WordEntry("that's", "/ðæts/", "contr.", "đó là (that is)"),
        "everyone's" to WordEntry("everyone's", "/ˈevriwʌnz/", "contr.", "mọi người đều / của mọi người"),
        "everyone" to WordEntry("everyone", "/ˈevriwʌn/", "pron.", "mọi người"),
        "believe" to WordEntry("believe", "/bɪˈliːv/", "v.", "tin tưởng, cho rằng"),
        "already" to WordEntry("already", "/ɔːlˈredi/", "adv.", "đã, rồi"),
        "work" to WordEntry("work", "/wɜːrk/", "v.", "hoạt động, làm việc"),
        "really" to WordEntry("really", "/ˈrɪəli/", "adv.", "thực sự"),
        "actually" to WordEntry("actually", "/ˈæktʃuəli/", "adv.", "thực ra, thực tế là"),
        "smoothly" to WordEntry("smoothly", "/ˈsmuːðli/", "adv.", "một cách mượt mà, trơn tru"),
        "quiet" to WordEntry("quiet", "/ˈkwaɪət/", "adj.", "im lặng, yên tĩnh"),
        "glad" to WordEntry("glad", "/ɡlæd/", "adj.", "vui mừng, hài lòng"),
        "good" to WordEntry("good", "/ɡʊd/", "adj.", "tốt, ổn, khỏe"),
        "nice" to WordEntry("nice", "/naɪs/", "adj.", "vui, đẹp, dễ chịu"),
        "welcome" to WordEntry("welcome", "/ˈwelkəm/", "v./n.", "chào mừng"),
        "livestream" to WordEntry("livestream", "/ˈlaɪvstriːm/", "n./v.", "phát trực tiếp"),
        "appreciate" to WordEntry("appreciate", "/əˈpriːʃieɪt/", "v.", "trân trọng, cảm kích"),
        "understand" to WordEntry("understand", "/ˌʌndərˈstænd/", "v.", "hiểu"),
        "speaker" to WordEntry("speaker", "/ˈspiːkər/", "n.", "người nói, loa"),
        "pronunciation" to WordEntry("pronunciation", "/prəˌnʌnsiˈeɪʃn/", "n.", "cách phát âm"),
        "comment" to WordEntry("comment", "/ˈkɑːment/", "n./v.", "bình luận"),
        "headphones" to WordEntry("headphones", "/ˈhedfoʊnz/", "n.", "tai nghe chụp đầu"),
        "background" to WordEntry("background", "/ˈbækɡraʊnd/", "n.", "nền, hậu cảnh"),
        "together" to WordEntry("together", "/təˈɡeðər/", "adv.", "cùng nhau"),
        "practice" to WordEntry("practice", "/ˈpræktɪs/", "v./n.", "luyện tập, thực hành"),
        "screen" to WordEntry("screen", "/skriːn/", "n.", "màn hình"),
        "tonight" to WordEntry("tonight", "/təˈnaɪt/", "adv.", "tối nay"),
        "join" to WordEntry("join", "/dʒɔɪn/", "v.", "tham gia"),
        "fast" to WordEntry("fast", "/fæst/", "adj./adv.", "nhanh"),
        "loud" to WordEntry("loud", "/laʊd/", "adj.", "to, ồn"),
        "music" to WordEntry("music", "/ˈmjuːzɪk/", "n.", "âm nhạc"),
        "leave" to WordEntry("leave", "/liːv/", "v.", "để lại, rời đi"),
        "tap" to WordEntry("tap", "/tæp/", "v.", "chạm vào"),
        "word" to WordEntry("word", "/wɜːrd/", "n.", "từ, lời nói"),
        "go" to WordEntry("go", "/ɡoʊ/", "v.", "đi, diễn ra"),
        "scar" to WordEntry("scar", "/skɑːr/", "n.", "vết sẹo"),
        "wait" to WordEntry("wait", "/weɪt/", "v.", "chờ đợi"),
        "stop" to WordEntry("stop", "/stɑːp/", "v.", "dừng lại"),
        "run" to WordEntry("run", "/rʌn/", "v.", "chạy, vận hành"),
        "try" to WordEntry("try", "/traɪ/", "v.", "thử, cố gắng")
    )

    fun cleanLookupKey(raw: String): String {
        return raw
            .trim { !it.isLetterOrDigit() && it != '\'' && it != '’' }
            .replace('’', '\'')
            .lowercase()
    }

    fun tokenizeSentence(sentence: String): List<WordToken> {
        return sentence
            .trim()
            .split(whitespaceRegex)
            .filter { it.isNotEmpty() }
            .map { raw ->
                WordToken(
                    display = raw,
                    lookupKey = cleanLookupKey(raw)
                )
            }
    }

    fun lookupWord(rawOrKey: String): WordEntry? {
        val key = cleanLookupKey(rawOrKey)
        if (key.isEmpty()) return null
        entries[key]?.let { return it }

        // Bỏ sở hữu cách 's nếu không phải dạng rút gọn quen thuộc
        val baseKey = when {
            key.endsWith("'s") && key.length > 3 && key !in keepApostropheS -> key.dropLast(2)
            key.endsWith("s'") && key.length > 3 -> key.dropLast(1)
            else -> key
        }
        if (baseKey != key) {
            entries[baseKey]?.let { return it }
        }

        val candidates = buildList {
            if (baseKey.endsWith("ing") && baseKey.length > 4) {
                val stem = baseKey.removeSuffix("ing")
                add(stem)
                add(stem + "e")
                if (stem.length >= 2 && stem.last() == stem[stem.length - 2]) {
                    add(stem.dropLast(1))
                }
            }
            if (baseKey.endsWith("ied") && baseKey.length > 4) {
                add(baseKey.removeSuffix("ied") + "y")
            }
            if (baseKey.endsWith("ed") && baseKey.length > 3) {
                val stem = baseKey.removeSuffix("ed")
                add(stem)
                add(stem + "e")
                if (stem.length >= 2 && stem.last() == stem[stem.length - 2]) {
                    add(stem.dropLast(1))
                }
            }
            if (baseKey.endsWith("ies") && baseKey.length > 4) {
                add(baseKey.removeSuffix("ies") + "y")
            }
            if (baseKey.endsWith("es") && baseKey.length > 3) {
                add(baseKey.removeSuffix("es"))
            }
            if (baseKey.endsWith("s") && baseKey.length > 2) {
                add(baseKey.removeSuffix("s"))
            }
        }
        return candidates.firstNotNullOfOrNull { entries[it] }
    }
}
