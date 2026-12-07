package com.automontage.pro

object SmartTextEngine {

    private val powerWords = setOf(
        "مفاجأة", "مفاجاه", "خطير", "خطيرة", "مجاناً", "مجانا", "ببلاش",
        "سر", "أسرار", "اسرار", "مستحيل", "كارثة", "كارثه", "أول", "اول",
        "أفضل", "افضل", "أقوى", "اقوى", "فوراً", "فورا", "حصرياً", "حصريا",
        "مذهل", "حقيقة", "حقيقه", "تحذير", "لازم", "مليون", "ألف", "الف",
        "مليار", "نهائياً", "نهائيا", "صدمة", "صدمه", "فضيحة", "فضيحه",
        "ناري", "نارية", "أسطوري", "اسطوري", "رسمياً", "رسميا", "عاجل",
        "ممنوع", "غلط", "صح", "تدمير", "انفجار", "رهيب", "خرافي",
        "تحدي", "بطل", "فوز", "خسارة", "أخيراً", "اخيرا", "بدون",
        "الأهلي", "الاهلي", "الزمالك", "بيراميدز", "احتفال", "تيشيرت",
        "الكونفدرالية", "كونفدرالية", "العالم", "كأس", "كاس", "جول",
        "القرآن", "قرآن", "الله", "سبحان", "الحمد", "تلاوة", "خاشعة"
    )

    private val numberRegex = Regex(".*[0-9٠-٩%\\u0024€£]+.*")
    private val punctuationRegex = Regex("[،.؟!؛:\"()\\[\\]{}]")

    fun tokenizeAndHighlight(phrase: String, highlightEnabled: Boolean): List<StyledWord> {
        val rawWords = phrase.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (rawWords.isEmpty()) return emptyList()

        if (!highlightEnabled) {
            return rawWords.map { StyledWord(it, "#FFFFFF", false) }
        }

        var anyHighlighted = false
        val styled = rawWords.map { token ->
            val stripped = token.replace(punctuationRegex, "")
            when {
                numberRegex.matches(stripped) -> {
                    anyHighlighted = true
                    StyledWord(token, "#00F0FF", true)
                }
                powerWords.contains(stripped) || powerWords.any { stripped.startsWith("ال$it") } -> {
                    anyHighlighted = true
                    StyledWord(token, "#FFD60A", true)
                }
                else -> {
                    StyledWord(token, "#FFFFFF", false)
                }
            }
        }.toMutableList()

        if (!anyHighlighted && styled.size >= 2) {
            val bestIdx = styled.indices.maxByOrNull { styled[it].word.length } ?: 0
            styled[bestIdx] = styled[bestIdx].copy(colorHex = "#00F0FF", isHighlighted = true)
        }

        return styled
    }

    fun generateHookIdeas(scriptText: String): List<String> {
        val clean = scriptText.trim()
        val keywords = clean.split(Regex("\\s+"))
            .map { it.replace(punctuationRegex, "") }
            .filter { it.length >= 4 }
            .distinct()
            .take(3)

        val topicHint = if (keywords.isNotEmpty()) {
            keywords.joinToString(" ")
        } else {
            "الموضوع ده"
        }

        return listOf(
            "🚨 اوعى تفوّت الحقيقة ورا $topicHint!",
            "⚡ سر خطير محدش هيقولك عليه في $topicHint!",
            "🔥 ٩٩٪ من الناس فاهمين $topicHint غلط!",
            "😱 شوف اللي حصل في $topicHint!",
            "💎 ٣ خطوات هتغيّر النتيجة تماماً!",
            "🕌 تلاوة وإنشاد خاشع يريح القلب"
        )
    }
}
