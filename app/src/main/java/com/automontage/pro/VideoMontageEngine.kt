package com.automontage.pro

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

@UnstableApi
object VideoMontageEngine {

    fun decodeSampledOverlayBitmap(context: Context, uri: Uri, maxDimension: Int): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            var sampleSize = 1
            while (boundsOpts.outWidth / sampleSize > maxDimension ||
                boundsOpts.outHeight / sampleSize > maxDimension
            ) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val rawBitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return null

            val rotationDeg = readExifRotation(context, uri)
            if (rotationDeg == 0) {
                rawBitmap
            } else {
                val matrix = Matrix().apply { postRotate(rotationDeg.toFloat()) }
                val rotated = Bitmap.createBitmap(
                    rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true
                )
                if (rotated != rawBitmap) rawBitmap.recycle()
                rotated
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readExifRotation(context: Context, uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                when (exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (_: Exception) {
            0
        }
    }

    fun createBlurredAmbientBackdrop(source: Bitmap): Bitmap {
        val targetW = 72
        val targetH = 128
        val small = Bitmap.createScaledBitmap(source, targetW, targetH, true)
        val blurred = fastStackBlur(small, 10)
        if (blurred != small) small.recycle()

        val dimCanvas = Canvas(blurred)
        dimCanvas.drawColor(Color.argb(95, 8, 12, 22))
        return blurred
    }

    private fun fastStackBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val pix = IntArray(w * h)
        src.getPixels(pix, 0, w, 0, 0, w, h)

        val wm = w - 1
        val hm = h - 1
        val div = radius + radius + 1
        val r = IntArray(w * h)
        val g = IntArray(w * h)
        val b = IntArray(w * h)
        val vmin = IntArray(max(w, h))

        var yw = 0
        var yi = 0
        for (y in 0 until h) {
            var rsum = 0
            var gsum = 0
            var bsum = 0
            for (i in -radius..radius) {
                val p = pix[yi + min(wm, max(i, 0))]
                rsum += (p shr 16) and 0xff
                gsum += (p shr 8) and 0xff
                bsum += p and 0xff
            }
            for (x in 0 until w) {
                r[yi] = rsum / div
                g[yi] = gsum / div
                b[yi] = bsum / div

                if (y == 0) vmin[x] = min(x + radius + 1, wm)
                val p1 = pix[yw + vmin[x]]
                val p2 = pix[yw + max(x - radius, 0)]

                rsum += ((p1 shr 16) and 0xff) - ((p2 shr 16) and 0xff)
                gsum += ((p1 shr 8) and 0xff) - ((p2 shr 8) and 0xff)
                bsum += (p1 and 0xff) - (p2 and 0xff)
                yi++
            }
            yw += w
        }

        for (x in 0 until w) {
            var rsum = 0
            var gsum = 0
            var bsum = 0
            var yp = -radius * w
            for (i in -radius..radius) {
                yi = max(0, yp) + x
                rsum += r[yi]
                gsum += g[yi]
                bsum += b[yi]
                yp += w
            }
            yi = x
            for (y in 0 until h) {
                pix[yi] = (0xff shl 24) or (rsum / div shl 16) or (gsum / div shl 8) or (bsum / div)
                if (x == 0) vmin[y] = min(y + radius + 1, hm) * w
                val p1 = x + vmin[y]
                val p2 = x + max(y - radius, 0) * w

                rsum += r[p1] - r[p2]
                gsum += g[p1] - g[p2]
                bsum += b[p1] - b[p2]
                yi += w
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pix, 0, w, 0, 0, w, h)
        return out
    }

    fun exportMontageVideo(
        context: Context,
        inputUri: Uri,
        videoWidth: Int,
        videoHeight: Int,
        durationMs: Long,
        config: MontageConfig,
        onCompleted: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        try {
            val isPortrait = videoHeight >= videoWidth
            val outW = if (isPortrait) 1080 else 1920
            val outH = if (isPortrait) 1920 else 1080

            val activeClips = if (config.autoJumpCutEnabled && config.jumpCutClips.isNotEmpty()) {
                config.jumpCutClips
            } else {
                listOf(JumpCutClip(0L, durationMs.coerceAtLeast(1000L), 0L, durationMs.coerceAtLeast(1000L)))
            }

            val editedItems = mutableListOf<EditedMediaItem>()
            for ((index, clip) in activeClips.withIndex()) {
                val (srcStartMs, srcEndMs, _, _) = clip
                val safeEndMs = srcEndMs.coerceAtLeast(srcStartMs + 300L)

                val mediaItem = MediaItem.Builder()
                    .setUri(inputUri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(srcStartMs.coerceAtLeast(0L))
                            .setEndPositionMs(safeEndMs)
                            .build()
                    )
                    .build()

                val clipEffects = mutableListOf<Effect>()
                val zoomScale = computeZoomForClip(config.zoomModeIndex, index)
                if (zoomScale != 1.0f) {
                    clipEffects.add(
                        ScaleAndRotateTransformation.Builder()
                            .setScale(zoomScale, zoomScale)
                            .build()
                    )
                }

                editedItems.add(
                    EditedMediaItem.Builder(mediaItem)
                        .setEffects(Effects(emptyList(), clipEffects))
                        .build()
                )
            }

            val dynamicOverlay = DynamicMontageOverlay(outW, outH, config)
            val overlayEffect = OverlayEffect(listOf(dynamicOverlay))

            val vocalDspProcessor = VocalStudioDspProcessor(
                noiseReductionEnabled = config.noiseReductionEnabled,
                cathedralReverbEnabled = config.cathedralReverbEnabled,
                sfxIndex = config.sfxIndex,
                sfxTimestampsMs = config.transitionTimestampsMs
            )

            val sequence = EditedMediaItemSequence(editedItems)
            val composition = Composition.Builder(listOf(sequence))
                .setEffects(Effects(listOf(vocalDspProcessor), listOf(overlayEffect)))
                .build()

            val tempOutFile = File(
                context.cacheDir,
                "automontage_v4_${System.currentTimeMillis()}.mp4"
            )
            if (tempOutFile.exists()) tempOutFile.delete()

            val transformer = Transformer.Builder(context)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        dynamicOverlay.release()
                        val savedLocation = saveToPublicMoviesGallery(context, tempOutFile)
                        tempOutFile.delete()
                        mainHandler.post {
                            onCompleted(savedLocation)
                        }
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        dynamicOverlay.release()
                        tempOutFile.delete()
                        mainHandler.post {
                            onError(exportException.localizedMessage ?: "خطأ غير متوقع في الرندر")
                        }
                    }
                })
                .build()

            transformer.start(composition, tempOutFile.absolutePath)
        } catch (e: Exception) {
            mainHandler.post {
                onError(e.localizedMessage ?: "تعذر تشغيل محرك المونتاج")
            }
        }
    }

    private fun computeZoomForClip(zoomModeIndex: Int, clipIndex: Int): Float {
        return when (zoomModeIndex) {
            0 -> if (clipIndex % 2 == 1) 1.09f else 1.0f
            1 -> 1.08f
            2 -> 1.05f
            else -> 1.0f
        }
    }

    private fun saveToPublicMoviesGallery(context: Context, sourceFile: File): String {
        val fileName = "AutoMontage_${System.currentTimeMillis()}.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/AutoMontagePro"
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val itemUri = resolver.insert(collection, values)
                if (itemUri != null) {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        FileInputStream(sourceFile).use { input ->
                            input.copyTo(out)
                        }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(itemUri, values, null, null)
                    "Movies/AutoMontagePro/$fileName"
                } else {
                    sourceFile.absolutePath
                }
            } else {
                val moviesDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "AutoMontagePro"
                )
                if (!moviesDir.exists()) moviesDir.mkdirs()
                val destFile = File(moviesDir, fileName)
                sourceFile.copyTo(destFile, overwrite = true)
                destFile.absolutePath
            }
        } catch (_: Exception) {
            sourceFile.absolutePath
        }
    }

    private class DynamicMontageOverlay(
        private val width: Int,
        private val height: Int,
        private val config: MontageConfig
    ) : BitmapOverlay() {

        private val pingPongBitmaps = arrayOf(
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888),
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        )
        private val pingPongCanvases = arrayOf(
            Canvas(pingPongBitmaps[0]),
            Canvas(pingPongBitmaps[1])
        )
        private var bufferIdx = 0

        private val resolvedHookText: String = resolveHookHeadline(config)

        private val hookBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hookBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = width * 0.0055f
        }
        private val hookTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setShadowLayer(12f, 0f, 4f, Color.argb(220, 0, 0, 0))
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        private val cardClipPath = Path()
        private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = width * 0.006f
            color = Color.parseColor("#00F5D4")
        }

        private val captionBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val captionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private val activeWordPillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            bufferIdx = 1 - bufferIdx
            val bmp = pingPongBitmaps[bufferIdx]
            val canvas = pingPongCanvases[bufferIdx]
            bmp.eraseColor(Color.TRANSPARENT)

            val timeMs = presentationTimeUs / 1000L

            drawOverlayImages(canvas, timeMs)
            drawProHookBanner(canvas, timeMs)
            if (config.captionsEnabled && config.captions.isNotEmpty()) {
                drawAnimatedCaptions(canvas, timeMs)
            }
            drawTransitionFlash(canvas, timeMs)

            return bmp
        }

        private fun resolveHookHeadline(cfg: MontageConfig): String {
            val manual = cfg.hookHeadline.trim()
            if (manual.isNotEmpty()) return manual

            val fullText = cfg.captions.joinToString(" ") { it.text }
            return when {
                fullText.contains("الاهلي") || fullText.contains("الأهلي") -> "إيه الاحتفال ده يا جماعة؟! 🔥⚽"
                fullText.contains("الزمالك") -> "كلام ناري عن الزمالك! ⚡🔥"
                fullText.contains("امام") || fullText.contains("إمام") -> "لقطة مثيرة للجدل! 😱🔥"
                fullText.isNotBlank() -> {
                    val firstWords = fullText.split(Regex("\\s+")).take(4).joinToString(" ")
                    "$firstWords 🔥"
                }
                else -> "شاهد للنهاية! ⚡🔥"
            }
        }

        private fun drawProHookBanner(canvas: Canvas, timeMs: Long) {
            val hookEndMs = 3800L
            if (timeMs < 0L || timeMs > hookEndMs) return

            val enterProgress = (timeMs.toFloat() / 360f).coerceIn(0f, 1f)
            val exitProgress = ((hookEndMs - timeMs).toFloat() / 320f).coerceIn(0f, 1f)

            // Spring overshoot curve for punchy entrance
            val springScale = if (enterProgress < 1f) {
                val t = enterProgress - 1f
                1f + t * t * (2.6f * t + 1.6f)
            } else {
                1f + 0.018f * sin((timeMs / 180.0)).toFloat()
            }

            val alphaFactor = min(enterProgress * 1.4f, exitProgress).coerceIn(0f, 1f)
            if (alphaFactor <= 0.02f) return

            val slideY = (1f - enterProgress) * (-height * 0.06f) - (1f - exitProgress) * (height * 0.05f)

            val (primaryAccent, secondaryAccent, hookEmoji) = getHookVisualTheme(config.hookType)

            val bannerW = width * 0.88f
            val bannerH = height * 0.088f
            val centerX = width * 0.5f
            val centerY = height * 0.115f + slideY

            canvas.save()
            canvas.translate(centerX, centerY)
            canvas.scale(springScale, springScale)

            val rect = RectF(-bannerW / 2f, -bannerH / 2f, bannerW / 2f, bannerH / 2f)
            val cornerRadius = bannerH * 0.28f

            // Dark glassmorphic pill background
            hookBgPaint.shader = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                intArrayOf(
                    Color.argb((235 * alphaFactor).toInt(), 12, 16, 28),
                    Color.argb((240 * alphaFactor).toInt(), 24, 14, 38)
                ),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, hookBgPaint)

            // Animated sweeping neon border
            val sweepPhase = ((timeMs % 1400L) / 1400f) * bannerW * 2f - bannerW
            hookBorderPaint.shader = LinearGradient(
                rect.left + sweepPhase, rect.top,
                rect.left + sweepPhase + bannerW * 0.65f, rect.bottom,
                intArrayOf(primaryAccent, Color.WHITE, secondaryAccent),
                null,
                Shader.TileMode.MIRROR
            )
            hookBorderPaint.alpha = (255 * alphaFactor).toInt()
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, hookBorderPaint)

            // Top floating hook tag badge
            val tagW = bannerW * 0.30f
            val tagH = bannerH * 0.34f
            val tagRect = RectF(-tagW / 2f, rect.top - tagH * 0.55f, tagW / 2f, rect.top + tagH * 0.45f)
            badgeBgPaint.color = primaryAccent
            badgeBgPaint.alpha = (255 * alphaFactor).toInt()
            canvas.drawRoundRect(tagRect, tagH * 0.5f, tagH * 0.5f, badgeBgPaint)

            badgeTextPaint.textSize = tagH * 0.64f
            badgeTextPaint.alpha = (255 * alphaFactor).toInt()
            val badgeBaseline = tagRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
            canvas.drawText("$hookEmoji ترند الآن", 0f, badgeBaseline, badgeTextPaint)

            // Main hook headline fitted cleanly inside banner
            var fontSize = bannerH * 0.40f
            hookTextPaint.textSize = fontSize
            while (hookTextPaint.measureText(resolvedHookText) > bannerW * 0.88f && fontSize > 24f) {
                fontSize -= 2f
                hookTextPaint.textSize = fontSize
            }
            hookTextPaint.alpha = (255 * alphaFactor).toInt()
            val textBaseline = rect.centerY() + (tagH * 0.14f) -
                (hookTextPaint.descent() + hookTextPaint.ascent()) / 2f
            canvas.drawText(resolvedHookText, 0f, textBaseline, hookTextPaint)

            canvas.restore()
        }

        private fun getHookVisualTheme(hookType: HookType): Triple<Int, Int, String> {
            val name = hookType.name.uppercase()
            return when {
                name.contains("FIRE") || name.contains("FLAME") ->
                    Triple(Color.parseColor("#FF5E1A"), Color.parseColor("#FFD166"), "🔥")
                name.contains("ALERT") || name.contains("SIREN") || name.contains("RED") ->
                    Triple(Color.parseColor("#FF2A5F"), Color.parseColor("#FF9F1C"), "🚨")
                name.contains("NEON") || name.contains("CYBER") ->
                    Triple(Color.parseColor("#B5179E"), Color.parseColor("#00F5D4"), "⚡")
                name.contains("GOLD") || name.contains("CROWN") ->
                    Triple(Color.parseColor("#FFD700"), Color.parseColor("#FF8C00"), "👑")
                else ->
                    Triple(Color.parseColor("#00F5D4"), Color.parseColor("#3A86FF"), "⚡")
            }
        }

        private fun drawOverlayImages(canvas: Canvas, timeMs: Long) {
            for (item in config.overlayImages) {
                val (fgBmp, bgBmp, startMs, endMs) = item
                if (timeMs !in startMs..endMs) continue

                val enterAlpha = ((timeMs - startMs).toFloat() / 220f).coerceIn(0f, 1f)
                val exitAlpha = ((endMs - timeMs).toFloat() / 220f).coerceIn(0f, 1f)
                val alpha = min(enterAlpha, exitAlpha).coerceIn(0f, 1f)
                val popScale = 0.92f + 0.08f * enterAlpha

                val cardRect = when (config.imageLayoutModeIndex) {
                    1 -> RectF(0f, 0f, width.toFloat(), height.toFloat())
                    2 -> RectF(width * 0.54f, height * 0.18f, width * 0.95f, height * 0.44f)
                    else -> RectF(width * 0.06f, height * 0.05f, width * 0.94f, height * 0.56f)
                }

                canvas.save()
                canvas.translate(cardRect.centerX(), cardRect.centerY())
                canvas.scale(popScale, popScale)
                canvas.translate(-cardRect.centerX(), -cardRect.centerY())

                val radius = if (config.imageLayoutModeIndex == 1) 0f else width * 0.036f
                cardClipPath.reset()
                cardClipPath.addRoundRect(cardRect, radius, radius, Path.Direction.CW)
                canvas.clipPath(cardClipPath)

                val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    this.alpha = (255 * alpha).toInt()
                }
                canvas.drawBitmap(bgBmp, null, cardRect, imgPaint)

                // Fit foreground image proportionally without distortion
                val scale = min(
                    cardRect.width() / fgBmp.width.toFloat(),
                    cardRect.height() / fgBmp.height.toFloat()
                )
                val drawW = fgBmp.width * scale
                val drawH = fgBmp.height * scale
                val dst = RectF(
                    cardRect.centerX() - drawW / 2f,
                    cardRect.centerY() - drawH / 2f,
                    cardRect.centerX() + drawW / 2f,
                    cardRect.centerY() + drawH / 2f
                )
                canvas.drawBitmap(fgBmp, null, dst, imgPaint)
                canvas.restore()

                if (config.imageLayoutModeIndex != 1) {
                    cardBorderPaint.alpha = (255 * alpha).toInt()
                    canvas.drawRoundRect(cardRect, radius, radius, cardBorderPaint)

                    // Top pill label
                    val pillW = width * 0.24f
                    val pillH = height * 0.032f
                    val pillRect = RectF(
                        cardRect.right - pillW - width * 0.03f,
                        cardRect.top + height * 0.015f,
                        cardRect.right - width * 0.03f,
                        cardRect.top + height * 0.015f + pillH
                    )
                    badgeBgPaint.color = Color.argb((220 * alpha).toInt(), 20, 24, 36)
                    canvas.drawRoundRect(pillRect, pillH * 0.5f, pillH * 0.5f, badgeBgPaint)

                    val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.WHITE
                        alpha = (255 * alpha).toInt()
                        textSize = pillH * 0.56f
                        textAlign = Paint.Align.CENTER
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    }
                    val baseY = pillRect.centerY() - (tagPaint.descent() + tagPaint.ascent()) / 2f
                    canvas.drawText("📌 توضيح", pillRect.centerX(), baseY, tagPaint)
                }
            }
        }

        private fun drawAnimatedCaptions(canvas: Canvas, timeMs: Long) {
            val activeSeg = config.captions.firstOrNull { timeMs in it.startMs..it.endMs } ?: return
            val words = activeSeg.styledWords
            if (words.isEmpty()) return

            val segDuration = (activeSeg.endMs - activeSeg.startMs).coerceAtLeast(250L)
            val progress = ((timeMs - activeSeg.startMs).toFloat() / segDuration.toFloat()).coerceIn(0f, 1f)
            val activeWordIdx = (progress * words.size).toInt().coerceIn(0, words.lastIndex)

            val popProgress = ((timeMs - activeSeg.startMs).toFloat() / 140f).coerceIn(0f, 1f)
            val popScale = 0.88f + 0.12f * popProgress

            val fontSize = width * 0.056f
            captionTextPaint.textSize = fontSize

            val spaceW = captionTextPaint.measureText(" ")
            val wordWidths = words.map { captionTextPaint.measureText(it.word) }
            val totalTextW = wordWidths.sum() + spaceW * (words.size - 1)

            val boxPadX = width * 0.045f
            val boxPadY = height * 0.018f
            val boxW = (totalTextW + boxPadX * 2f).coerceAtMost(width * 0.92f)
            val boxH = fontSize * 1.65f + boxPadY
            val centerX = width * 0.5f
            val centerY = height * 0.77f

            canvas.save()
            canvas.translate(centerX, centerY)
            canvas.scale(popScale, popScale)

            val boxRect = RectF(-boxW / 2f, -boxH / 2f, boxW / 2f, boxH / 2f)
            if (config.captionStyleIndex != 2) {
                captionBoxPaint.color = if (config.captionStyleIndex == 1) {
                    Color.argb(215, 10, 12, 20)
                } else {
                    Color.argb(195, 14, 18, 30)
                }
                canvas.drawRoundRect(boxRect, boxH * 0.34f, boxH * 0.34f, captionBoxPaint)
            }

            // Draw RTL Arabic words from right to left
            var cursorRight = totalTextW / 2f
            val textBaseline = -(captionTextPaint.descent() + captionTextPaint.ascent()) / 2f

            for (i in words.indices) {
                val sw = words[i]
                val wWidth = wordWidths[i]
                val wordLeft = cursorRight - wWidth

                val parsedColor = try {
                    Color.parseColor(sw.colorHex)
                } catch (_: Exception) {
                    Color.WHITE
                }

                if (config.captionStyleIndex == 0 && i == activeWordIdx) {
                    activeWordPillPaint.color = if (parsedColor != Color.WHITE) {
                        parsedColor
                    } else {
                        Color.parseColor("#FF2A6D")
                    }
                    val pillRect = RectF(
                        wordLeft - 12f,
                        -fontSize * 0.72f,
                        cursorRight + 12f,
                        fontSize * 0.62f
                    )
                    canvas.drawRoundRect(pillRect, 16f, 16f, activeWordPillPaint)
                    captionTextPaint.color = Color.WHITE
                } else {
                    captionTextPaint.color = parsedColor
                }

                captionTextPaint.setShadowLayer(8f, 0f, 3f, Color.BLACK)
                canvas.drawText(sw.word, wordLeft, textBaseline, captionTextPaint)

                cursorRight = wordLeft - spaceW
            }

            canvas.restore()
        }

        private fun drawTransitionFlash(canvas: Canvas, timeMs: Long) {
            if (config.transitionIndex == 3) return
            for (tMs in config.transitionTimestampsMs) {
                val delta = timeMs - tMs
                if (delta in 0L..140L) {
                    val alpha = ((1f - delta / 140f) * 95f).toInt().coerceIn(0, 95)
                    val flashColor = when (config.transitionIndex) {
                        1 -> Color.argb(alpha, 0, 245, 212)
                        2 -> Color.argb(alpha, 255, 214, 10)
                        else -> Color.argb(alpha, 255, 255, 255)
                    }
                    canvas.drawColor(flashColor)
                    break
                }
            }
        }

        fun release() {
            pingPongBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private class VocalStudioDspProcessor(
        private val noiseReductionEnabled: Boolean,
        private val cathedralReverbEnabled: Boolean,
        private val sfxIndex: Int,
        private val sfxTimestampsMs: List<Long>
    ) : BaseAudioProcessor() {

        private var sampleRate = 44100
        private var channelCount = 1
        private var processedSamples = 0L

        // Cascaded 2nd-order High-Pass Filter coefficients (cuts car/wind rumble < 155Hz)
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private val hpX1 = DoubleArray(8)
        private val hpX2 = DoubleArray(8)
        private val hpY1 = DoubleArray(8)
        private val hpY2 = DoubleArray(8)
        private val hp2X1 = DoubleArray(8)
        private val hp2X2 = DoubleArray(8)
        private val hp2Y1 = DoubleArray(8)
        private val hp2Y2 = DoubleArray(8)

        // Adaptive noise gate & floor tracker
        private var noiseFloorRms = 420.0
        private var gateGain = 1.0

        // Cathedral reverb comb buffers
        private var reverbDelay1 = FloatArray(1)
        private var reverbDelay2 = FloatArray(1)
        private var reverbDelay3 = FloatArray(1)
        private var revIdx1 = 0
        private var revIdx2 = 0
        private var revIdx3 = 0

        override fun onConfigure(
            inputAudioFormat: AudioProcessor.AudioFormat
        ): AudioProcessor.AudioFormat {
            sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8000)
            channelCount = inputAudioFormat.channelCount.coerceAtLeast(1)
            computeHighPassCoeffs(155.0, sampleRate.toDouble())

            reverbDelay1 = FloatArray((sampleRate * 0.067).toInt().coerceAtLeast(64))
            reverbDelay2 = FloatArray((sampleRate * 0.097).toInt().coerceAtLeast(64))
            reverbDelay3 = FloatArray((sampleRate * 0.137).toInt().coerceAtLeast(64))
            revIdx1 = 0
            revIdx2 = 0
            revIdx3 = 0

            return inputAudioFormat
        }

        private fun computeHighPassCoeffs(cutoffHz: Double, fs: Double) {
            val w0 = 2.0 * PI * cutoffHz / fs
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / (2.0 * 0.7071)
            val a0 = 1.0 + alpha
            b0 = ((1.0 + cosW0) / 2.0) / a0
            b1 = (-(1.0 + cosW0)) / a0
            b2 = ((1.0 + cosW0) / 2.0) / a0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha) / a0
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val remaining = inputBuffer.remaining()
            if (remaining <= 0) return

            val outBuffer = replaceOutputBuffer(remaining)
            inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
            outBuffer.order(ByteOrder.LITTLE_ENDIAN)

            val totalShorts = remaining / 2
            val frames = totalShorts / channelCount

            for (f in 0 until frames) {
                val frameStartPos = inputBuffer.position()
                var frameEnergySum = 0.0
                val filteredFrame = DoubleArray(channelCount)

                for (ch in 0 until channelCount) {
                    val rawSample = inputBuffer.short.toDouble()
                    var s = rawSample

                    if (noiseReductionEnabled) {
                        val c = ch.coerceAtMost(7)
                        // Stage 1 High-Pass (removes car engine rumble)
                        val y1 = b0 * s + b1 * hpX1[c] + b2 * hpX2[c] - a1 * hpY1[c] - a2 * hpY2[c]
                        hpX2[c] = hpX1[c]
                        hpX1[c] = s
                        hpY2[c] = hpY1[c]
                        hpY1[c] = y1

                        // Stage 2 High-Pass (24dB/oct steepness)
                        val y2 = b0 * y1 + b1 * hp2X1[c] + b2 * hp2X2[c] - a1 * hp2Y1[c] - a2 * hp2Y2[c]
                        hp2X2[c] = hp2X1[c]
                        hp2X1[c] = y1
                        hp2Y2[c] = hp2Y1[c]
                        hp2Y1[c] = y2
                        s = y2
                    }

                    filteredFrame[ch] = s
                    frameEnergySum += abs(s)
                }

                val avgLevel = frameEnergySum / channelCount

                if (noiseReductionEnabled) {
                    // Track stationary car/wind noise floor slowly
                    if (avgLevel < noiseFloorRms * 1.45) {
                        noiseFloorRms = noiseFloorRms * 0.996 + avgLevel * 0.004
                    } else {
                        noiseFloorRms = noiseFloorRms * 0.9997 + avgLevel * 0.0003
                    }

                    val threshold = max(noiseFloorRms * 1.65, 580.0)
                    val targetGain = if (avgLevel >= threshold) {
                        1.18 // Slight vocal presence boost during speech
                    } else {
                        0.12 // Attenuate background car noise by ~88% during pauses
                    }

                    val coeff = if (targetGain > gateGain) 0.035 else 0.0035
                    gateGain += (targetGain - gateGain) * coeff
                } else {
                    gateGain = 1.0
                }

                val currentMs = (processedSamples * 1000L) / sampleRate
                val sfxVal = synthesizeSfxSample(currentMs)

                for (ch in 0 until channelCount) {
                    var outSample = filteredFrame[ch] * gateGain

                    if (cathedralReverbEnabled) {
                        val d1 = reverbDelay1[revIdx1].toDouble()
                        val d2 = reverbDelay2[revIdx2].toDouble()
                        val d3 = reverbDelay3[revIdx3].toDouble()
                        val wet = (d1 + d2 + d3) * 0.33

                        reverbDelay1[revIdx1] = (outSample + d1 * 0.48).toFloat()
                        reverbDelay2[revIdx2] = (outSample + d2 * 0.44).toFloat()
                        reverbDelay3[revIdx3] = (outSample + d3 * 0.40).toFloat()

                        if (ch == channelCount - 1) {
                            revIdx1 = (revIdx1 + 1) % reverbDelay1.size
                            revIdx2 = (revIdx2 + 1) % reverbDelay2.size
                            revIdx3 = (revIdx3 + 1) % reverbDelay3.size
                        }
                        outSample = outSample * 0.85 + wet * 0.32
                    }

                    outSample += sfxVal

                    // Soft limiter to prevent clipping
                    val limited = tanh(outSample / 32768.0) * 32000.0
                    outBuffer.putShort(limited.toInt().coerceIn(-32768, 32767).toShort())
                }

                processedSamples++
                if (inputBuffer.position() - frameStartPos < channelCount * 2) {
                    break
                }
            }

            outBuffer.flip()
        }

        private fun synthesizeSfxSample(currentMs: Long): Double {
            if (sfxIndex >= 4 || sfxTimestampsMs.isEmpty()) return 0.0
            for (tMs in sfxTimestampsMs) {
                val deltaMs = currentMs - tMs
                if (deltaMs in 0L..240L) {
                    val tSec = deltaMs / 1000.0
                    val env = exp(-tSec * 14.0) * 6500.0
                    return when (sfxIndex) {
                        1 -> sin(2.0 * PI * (120.0 - tSec * 320.0) * tSec) * env * 1.4
                        2 -> sin(2.0 * PI * (950.0 + sin(tSec * 180.0) * 420.0) * tSec) * env
                        3 -> sin(2.0 * PI * (680.0 + tSec * 1400.0) * tSec) * env * 0.85
                        else -> sin(2.0 * PI * (240.0 + tSec * 900.0) * tSec) * env
                    }
                }
            }
            return 0.0
        }

        override fun onReset() {
            processedSamples = 0L
            gateGain = 1.0
            noiseFloorRms = 420.0
            hpX1.fill(0.0)
            hpX2.fill(0.0)
            hpY1.fill(0.0)
            hpY2.fill(0.0)
            hp2X1.fill(0.0)
            hp2X2.fill(0.0)
            hp2Y1.fill(0.0)
            hp2Y2.fill(0.0)
        }
    }
}
