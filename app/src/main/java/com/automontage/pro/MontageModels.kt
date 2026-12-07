package com.automontage.pro

import android.graphics.Bitmap
import android.net.Uri

enum class HookType(val id: Int, val emoji: String, val titleAr: String, val subtitleAr: String) {
    THUNDER(0, "⚡", "هوك الرعد والبرق", "صواعق + وميض خاطف"),
    CLOUD(1, "☁️", "هوك السحابة والضباب", "انقشاع سحب سينمائي"),
    FIRE_SHOCKWAVE(2, "🔥", "هوك الموجة النارية", "انفجار حلقي + شرار"),
    CYBER_GLITCH(3, "👾", "هوك الجليتش الرقمي", "تقطيع ألوان RGB"),
    CINEMA_SCOPE(4, "🎬", "هوك الزوم السينمائي", "فتح كادر + بانر بارز"),
    NEON_HUD(5, "💠", "هوك إطار النيون", "إطار متوهج + نبض")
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
    val startMs: Long,
    val endMs: Long
)

data class MontageConfig(
    val hookType: HookType,
    val hookHeadline: String,
    val autoJumpCutEnabled: Boolean,
    val jumpCutClips: List<JumpCutClip>,
    val captionsEnabled: Boolean,
    val smartHighlightEnabled: Boolean,
    val captions: List<CaptionSegment>,
    val zoomModeIndex: Int,           // 0: Auto Zoom In/Out, 1: Zoom In, 2: Zoom Out, 3: None
    val transitionIndex: Int,         // 0: Flash Zoom Punch, 1: Glitch Cut, 2: Cinema Wipe, 3: Smooth Fade
    val sfxIndex: Int,                // 0: Whoosh, 1: Bass Impact, 2: Glitch Zap, 3: Pop Chime, 4: Mute
    val transitionTimestampsMs: List<Long>,
    val imageLayoutModeIndex: Int,    // 0: Top Explainer Card, 1: Full-Width B-Roll, 2: Corner PiP
    val overlayImages: List<PreparedOverlayImage>
)
