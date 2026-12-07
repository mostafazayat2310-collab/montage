package com.automontage.pro

import android.graphics.Bitmap
import android.net.Uri

enum class HookType(
    val id: Int,
    val emoji: String,
    val badgeText: String,
    val titleAr: String,
    val subtitleAr: String
) {
    THUNDER(0, "⚡", "⚡ مفاجأة مدوية", "هوك الرعد والبرق", "بادج عاجل + صواعق علوية"),
    CLOUD(1, "🔥", "🔥 خبر عاجل", "هوك النبض الناري", "إطار ذهبي متوهج + لمعة"),
    FIRE_SHOCKWAVE(2, "🚨", "🚨 حقيقة صادمة", "هوك التحذير الأحمر", "تدرج قرمزي + وميض ساطع"),
    CYBER_GLITCH(3, "👾", "👾 تحليل حصري", "هوك الجليتش الرقمي", "خطوط نيون + نبض رقمي"),
    CINEMA_SCOPE(4, "🎬", "🎬 القصة الكاملة", "هوك السينما الفاخر", "كادر سينمائي + ذهب ملكي"),
    NEON_HUD(5, "🕌", "🕌 تلاوة وإنشاد", "هوك النور الهادئ", "زوايا مضيئة + هدوء بصري")
}

data class StyledWord(
    val word: String,
    val colorHex: String,
    val isHighlighted: Boolean
)

data class CaptionSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val styledWords: List<StyledWord>
)

data class JumpCutClip(
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val outputStartMs: Long,
    val outputEndMs: Long
)

data class OverlayImageItem(
    val uri: Uri,
    val label: String,
    var startSec: Float,
    var durationSec: Float
)

data class PreparedOverlayImage(
    val bitmap: Bitmap,
    val blurredBackdrop: Bitmap,
    val startMs: Long,
    val endMs: Long
)

data class MontageConfig(
    val hookType: HookType,
    val hookHeadline: String,
    val autoJumpCutEnabled: Boolean,
    val jumpCutClips: List<JumpCutClip>,
    val noiseReductionEnabled: Boolean,
    val cathedralReverbEnabled: Boolean,
    val captionsEnabled: Boolean,
    val captionStyleIndex: Int,
    val smartHighlightEnabled: Boolean,
    val captions: List<CaptionSegment>,
    val zoomModeIndex: Int,
    val transitionIndex: Int,
    val sfxIndex: Int,
    val transitionTimestampsMs: List<Long>,
    val imageLayoutModeIndex: Int,
    val overlayImages: List<PreparedOverlayImage>
)
