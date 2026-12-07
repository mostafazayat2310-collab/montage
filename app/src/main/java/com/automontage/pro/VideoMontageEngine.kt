@file:OptIn(androidx.media3.common.util.UnstableApi::class)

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
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import java.io.File
import java.io.FileInputStream
import kotlin.math.PI
import kotlin.math.sin

object VideoMontageEngine {

    fun decodeSampledOverlayBitmap(context: Context, uri: Uri, maxDim: Int = 1080): Bitmap? {
        return try {
            val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, optsBounds)
            }
            var sampleSize = 1
            while (optsBounds.outWidth / sampleSize > maxDim || optsBounds.outHeight / sampleSize > maxDim) {
                sampleSize *= 2
            }
            val optsDecode = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, optsDecode)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun createBlurredAmbientBackdrop(src: Bitmap): Bitmap {
        val tinyW = 28
        val tinyH = ((src.height.toFloat() / src.width.toFloat().coerceAtLeast(1f)) * tinyW)
            .toInt()
            .coerceIn(18, 56)
        val downscaled = Bitmap.createScaledBitmap(src, tinyW, tinyH, true)
        val upscaled = Bitmap.createScaledBitmap(downscaled, tinyW * 6, tinyH * 6, true)
        if (downscaled != upscaled) downscaled.recycle()

        val canvas = Canvas(upscaled)
        canvas.drawColor(Color.argb(115, 6, 10, 20))
        return upscaled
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
        val outWidth = if (videoWidth >= videoHeight) 1920 else 1080
        val outHeight = if (videoWidth >= videoHeight) 1080 else 1920

        val clips = if (config.autoJumpCutEnabled && config.jumpCutClips.isNotEmpty()) {
            config.jumpCutClips
        } else {
            listOf(JumpCutClip(0L, durationMs, 0L, durationMs))
        }

        val finalTimelineDurationMs = clips.last().outputEndMs.coerceAtLeast(1000L)

        val jumpCutBoundaries = if (clips.size > 1) {
            clips.drop(1).map { it.outputStartMs }
        } else {
            config.transitionTimestampsMs
        }
        val allSfxTimestamps = (jumpCutBoundaries + config.overlayImages.map { it.startMs })
            .distinct()
            .sorted()

        val effectiveConfig = config.copy(transitionTimestampsMs = jumpCutBoundaries)

        val hookSfx = SoundFxGenerator.generateSfxPcm(SoundFxGenerator.getHookSfxType(config.hookType))
        val transSfx = SoundFxGenerator.generateSfxPcm(config.sfxIndex)

        val editedItems = mutableListOf<EditedMediaItem>()

        for ((clipIndex, clip) in clips.withIndex()) {
            val mediaItemBuilder = MediaItem.Builder().setUri(inputUri)
            if (clips.size > 1 || clip.sourceStartMs > 0L || clip.sourceEndMs < durationMs) {
                mediaItemBuilder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(clip.sourceStartMs)
                        .setEndPositionMs(clip.sourceEndMs)
                        .build()
                )
            }

            val audioProcessor = SfxMixerAudioProcessor(
                clipOffsetMs = clip.outputStartMs,
                noiseReductionEnabled = config.noiseReductionEnabled,
                cathedralReverbEnabled = config.cathedralReverbEnabled,
                hookSfxPcm44k = hookSfx,
                transitionSfxPcm44k = transSfx,
                transitionTimestampsMs = allSfxTimestamps
            )

            val zoomTransformation = MatrixTransformation { presentationTimeUs ->
                val localMs = presentationTimeUs / 1000L
                val globalMs = clip.outputStartMs + localMs
                val matrix = Matrix()
                val scale = computeZoomScale(
                    globalTimeMs = globalMs,
                    localTimeMs = localMs,
                    clipDurationMs = (clip.outputEndMs - clip.outputStartMs).coerceAtLeast(350L),
                    clipIndex = clipIndex,
                    totalDurationMs = finalTimelineDurationMs,
                    config = effectiveConfig
                )
                matrix.setScale(scale, scale)
                matrix
            }

            val dynamicOverlay = MontageCanvasOverlay(
                width = outWidth,
                height = outHeight,
                clipOffsetMs = clip.outputStartMs,
                config = effectiveConfig
            )
            val overlayEffect = OverlayEffect(ImmutableList.of(dynamicOverlay))

            val effects = Effects(
                listOf(audioProcessor),
                listOf(zoomTransformation, overlayEffect)
            )

            editedItems.add(
                EditedMediaItem.Builder(mediaItemBuilder.build())
                    .setEffects(effects)
                    .build()
            )
        }

        val sequence = EditedMediaItemSequence(editedItems)
        val composition = Composition.Builder(listOf(sequence)).build()

        val tempOutFile = File(context.cacheDir, "montage_ai_${System.currentTimeMillis()}.mp4")
        if (tempOutFile.exists()) tempOutFile.delete()

        val transformer = Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(comp: Composition, exportResult: ExportResult) {
                    val savedPath = saveVideoToGallery(context, tempOutFile)
                    tempOutFile.delete()
                    config.overlayImages.forEach {
                        if (!it.bitmap.isRecycled) it.bitmap.recycle()
                        if (!it.blurredBackdrop.isRecycled) it.blurredBackdrop.recycle()
                    }
                    onCompleted(savedPath)
                }

                override fun onError(
                    comp: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    tempOutFile.delete()
                    config.overlayImages.forEach {
                        if (!it.bitmap.isRecycled) it.bitmap.recycle()
                        if (!it.blurredBackdrop.isRecycled) it.blurredBackdrop.recycle()
                    }
                    onError(exportException.localizedMessage ?: "حدث خطأ أثناء معالجة الفيديو")
                }
            })
            .build()

        transformer.start(composition, tempOutFile.absolutePath)
    }

    private fun computeZoomScale(
        globalTimeMs: Long,
        localTimeMs: Long,
        clipDurationMs: Long,
        clipIndex: Int,
        totalDurationMs: Long,
        config: MontageConfig
    ): Float {
        val total = totalDurationMs.coerceAtLeast(1000L)
        val progress = (globalTimeMs.toFloat() / total.toFloat()).coerceIn(0f, 1f)

        var transitionPunch = 0f
        for (cutMs in config.transitionTimestampsMs) {
            val diff = globalTimeMs - cutMs
            if (diff in 0L..250L) {
                val p = 1f - (diff / 250f)
                transitionPunch = 0.14f * sin(p * PI).toFloat()
                break
            }
        }

        val baseScale = when (config.zoomModeIndex) {
            0 -> {
                if (config.autoJumpCutEnabled && config.jumpCutClips.size > 1) {
                    val localP = (localTimeMs.toFloat() / clipDurationMs.toFloat()).coerceIn(0f, 1f)
                    if (clipIndex % 2 == 0) 1.0f + 0.16f * localP else 1.16f - 0.16f * localP
                } else {
                    val cycle = (globalTimeMs / 2600L).toInt()
                    val localP = ((globalTimeMs % 2600L) / 2600f).coerceIn(0f, 1f)
                    if (cycle % 2 == 0) 1.0f + 0.18f * localP else 1.18f - 0.18f * localP
                }
            }
            1 -> 1.0f + 0.22f * progress
            2 -> 1.22f - 0.22f * progress
            else -> 1.0f
        }

        return (baseScale + transitionPunch).coerceIn(1.0f, 1.42f)
    }

    private fun saveVideoToGallery(context: Context, tempFile: File): String {
        val fileName = "AutoMontageAI_${System.currentTimeMillis()}.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AutoMontagePro")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(tempFile).use { input ->
                            input.copyTo(out)
                        }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    "Movies/AutoMontagePro/$fileName"
                } else {
                    tempFile.absolutePath
                }
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "AutoMontagePro"
                )
                dir.mkdirs()
                val dest = File(dir, fileName)
                tempFile.copyTo(dest, overwrite = true)
                dest.absolutePath
            }
        } catch (_: Exception) {
            tempFile.absolutePath
        }
    }

    private class MontageCanvasOverlay(
        private val width: Int,
        private val height: Int,
        private val clipOffsetMs: Long,
        private val config: MontageConfig
    ) : BitmapOverlay() {

        private val bitmapA = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        private val bitmapB = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        private var useA = true

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        private val wordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }
        private val clipPath = Path()

        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            val bmp = if (useA) bitmapA else bitmapB
            useA = !useA

            val canvas = Canvas(bmp)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

            val timeMs = clipOffsetMs + (presentationTimeUs / 1000L)

            drawOverlayImages(canvas, timeMs)

            if (timeMs in 0L..3200L) {
                val hookProgress = (timeMs / 3200f).coerceIn(0f, 1f)
                drawProHookBanner(canvas, timeMs, hookProgress)
            }

            drawTransitionEffect(canvas, timeMs)

            if (config.captionsEnabled && config.captions.isNotEmpty()) {
                drawProActiveCaption(canvas, timeMs)
            }

            return bmp
        }

        private fun drawOverlayImages(canvas: Canvas, timeMs: Long) {
            val activeImg = config.overlayImages.lastOrNull { timeMs in it.startMs..it.endMs } ?: return
            if (activeImg.bitmap.isRecycled) return

            val w = width.toFloat()
            val h = height.toFloat()
            val elapsed = (timeMs - activeImg.startMs).coerceAtLeast(0L)
            val remaining = (activeImg.endMs - timeMs).coerceAtLeast(0L)
            val totalDur = (activeImg.endMs - activeImg.startMs).coerceAtLeast(300L)

            val enterP = (elapsed / 220f).coerceIn(0f, 1f)
            val exitP = (remaining / 200f).coerceIn(0f, 1f)
            val alphaFactor = minOf(enterP, exitP)
            val lifeProgress = (elapsed.toFloat() / totalDur.toFloat()).coerceIn(0f, 1f)

            val springScale = if (enterP < 1f) (0.90f + 0.10f * sin(enterP * (PI / 2.0)).toFloat()) else 1.0f
            val kenBurnsScale = 1.0f + 0.06f * lifeProgress

            val srcW = activeImg.bitmap.width.toFloat().coerceAtLeast(1f)
            val srcH = activeImg.bitmap.height.toFloat().coerceAtLeast(1f)
            val aspect = srcW / srcH

            val frameRect = when (config.imageLayoutModeIndex) {
                1 -> {
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb((225 * alphaFactor).toInt(), 6, 10, 18)
                    canvas.drawRect(0f, 0f, w, h, paint)
                    RectF(w * 0.06f, h * 0.11f, w * 0.94f, h * 0.77f)
                }
                2 -> {
                    RectF(w * 0.46f, h * 0.06f, w * 0.94f, h * 0.36f)
                }
                else -> {
                    RectF(w * 0.08f, h * 0.13f, w * 0.92f, h * 0.49f)
                }
            }

            canvas.save()
            canvas.scale(springScale, springScale, frameRect.centerX(), frameRect.centerY())

            paint.style = Paint.Style.FILL
            paint.color = Color.argb((195 * alphaFactor).toInt(), 0, 0, 0)
            canvas.drawRoundRect(
                RectF(frameRect.left + 8f, frameRect.top + 16f, frameRect.right + 8f, frameRect.bottom + 16f),
                32f, 32f, paint
            )

            clipPath.reset()
            clipPath.addRoundRect(frameRect, 30f, 30f, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)

            if (!activeImg.blurredBackdrop.isRecycled) {
                val bgAspect = activeImg.blurredBackdrop.width.toFloat() / activeImg.blurredBackdrop.height.toFloat().coerceAtLeast(1f)
                val fillW: Float
                val fillH: Float
                if (frameRect.width() / frameRect.height() > bgAspect) {
                    fillW = frameRect.width() * 1.15f
                    fillH = fillW / bgAspect
                } else {
                    fillH = frameRect.height() * 1.15f
                    fillW = fillH * bgAspect
                }
                val bgRect = RectF(
                    frameRect.centerX() - fillW / 2f,
                    frameRect.centerY() - fillH / 2f,
                    frameRect.centerX() + fillW / 2f,
                    frameRect.centerY() + fillH / 2f
                )
                imgPaint.alpha = (255 * alphaFactor).toInt()
                canvas.drawBitmap(activeImg.blurredBackdrop, null, bgRect, imgPaint)
            } else {
                paint.style = Paint.Style.FILL
                paint.color = Color.argb((240 * alphaFactor).toInt(), 15, 23, 42)
                canvas.drawRect(frameRect, paint)
            }

            val pad = 16f
            val availW = frameRect.width() - pad * 2f
            val availH = frameRect.height() - pad * 2f
            val drawW: Float
            val drawH: Float
            if (availW / availH > aspect) {
                drawH = availH
                drawW = drawH * aspect
            } else {
                drawW = availW
                drawH = drawW / aspect
            }

            val imgRect = RectF(
                frameRect.centerX() - drawW / 2f,
                frameRect.centerY() - drawH / 2f,
                frameRect.centerX() + drawW / 2f,
                frameRect.centerY() + drawH / 2f
            )

            canvas.save()
            canvas.scale(kenBurnsScale, kenBurnsScale, frameRect.centerX(), frameRect.centerY())
            imgPaint.alpha = (255 * alphaFactor).toInt()
            canvas.drawBitmap(activeImg.bitmap, null, imgRect, imgPaint)
            canvas.restore()

            canvas.restore()

            strokePaint.color = Color.argb((245 * alphaFactor).toInt(), 0, 240, 255)
            strokePaint.strokeWidth = 5f
            canvas.drawRoundRect(frameRect, 30f, 30f, strokePaint)

            val tagW = w * 0.22f
            val tagH = h * 0.026f
            val tagRect = RectF(
                frameRect.right - tagW - 22f,
                frameRect.top - tagH * 0.5f,
                frameRect.right - 22f,
                frameRect.top + tagH * 0.5f
            )
            paint.style = Paint.Style.FILL
            paint.color = Color.argb((250 * alphaFactor).toInt(), 255, 42, 109)
            canvas.drawRoundRect(tagRect, 16f, 16f, paint)

            badgePaint.textSize = w * 0.026f
            badgePaint.color = Color.argb((255 * alphaFactor).toInt(), 255, 255, 255)
            canvas.drawText("📌 توضيح", tagRect.centerX(), tagRect.centerY() + badgePaint.textSize * 0.34f, badgePaint)

            canvas.restore()
        }

        private fun drawProHookBanner(canvas: Canvas, timeMs: Long, p: Float) {
            val w = width.toFloat()
            val h = height.toFloat()
            val fadeOut = if (p > 0.80f) (1f - (p - 0.80f) / 0.20f).coerceIn(0f, 1f) else 1f
            val alpha = (255 * fadeOut).toInt()

            when (config.hookType) {
                HookType.THUNDER -> {
                    if (timeMs < 140L) {
                        paint.style = Paint.Style.FILL
                        paint.color = Color.argb(75, 190, 248, 255)
                        canvas.drawRect(0f, 0f, w, h, paint)
                    }
                    strokePaint.color = Color.argb(alpha, 0, 240, 255)
                    strokePaint.strokeWidth = 7f
                    val leftBolt = Path().apply {
                        moveTo(w * 0.10f, 0f)
                        lineTo(w * 0.04f, h * 0.09f)
                        lineTo(w * 0.09f, h * 0.10f)
                        lineTo(w * 0.03f, h * 0.18f)
                    }
                    val rightBolt = Path().apply {
                        moveTo(w * 0.90f, 0f)
                        lineTo(w * 0.96f, h * 0.09f)
                        lineTo(w * 0.91f, h * 0.10f)
                        lineTo(w * 0.97f, h * 0.18f)
                    }
                    canvas.drawPath(leftBolt, strokePaint)
                    canvas.drawPath(rightBolt, strokePaint)
                }
                HookType.CLOUD, HookType.FIRE_SHOCKWAVE -> {
                    val pulse = 0.82f + 0.18f * sin(p * 14.0).toFloat()
                    strokePaint.color = Color.argb((235 * fadeOut * pulse).toInt(), 255, 180, 0)
                    strokePaint.strokeWidth = 10f
                    canvas.drawRoundRect(RectF(16f, 16f, w - 16f, h - 16f), 36f, 36f, strokePaint)
                }
                HookType.CYBER_GLITCH -> {
                    paint.style = Paint.Style.FILL
                    val offset = sin((p * 24f).toDouble()).toFloat() * 30f
                    paint.color = Color.argb((190 * fadeOut).toInt(), 0, 240, 255)
                    canvas.drawRect(0f, 0f, w * 0.65f + offset, 12f, paint)
                    paint.color = Color.argb((190 * fadeOut).toInt(), 255, 42, 109)
                    canvas.drawRect(w * 0.35f + offset, h - 12f, w, h, paint)
                }
                HookType.CINEMA_SCOPE -> {
                    val barH = h * 0.042f
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb((235 * fadeOut).toInt(), 5, 8, 15)
                    canvas.drawRect(0f, 0f, w, barH, paint)
                    canvas.drawRect(0f, h - barH, w, h, paint)
                }
                HookType.NEON_HUD -> {
                    val pulse = 0.80f + 0.20f * sin(p * 14.0).toFloat()
                    strokePaint.color = Color.argb((240 * fadeOut * pulse).toInt(), 0, 240, 255)
                    strokePaint.strokeWidth = 8f
                    val c = 72f
                    canvas.drawLine(28f, 28f, 28f + c, 28f, strokePaint)
                    canvas.drawLine(28f, 28f, 28f, 28f + c, strokePaint)
                    canvas.drawLine(w - 28f, 28f, w - 28f - c, 28f, strokePaint)
                    canvas.drawLine(w - 28f, 28f, w - 28f, 28f + c, strokePaint)
                    canvas.drawLine(28f, h - 28f, 28f + c, h - 28f, strokePaint)
                    canvas.drawLine(28f, h - 28f, 28f, h - 28f - c, strokePaint)
                    canvas.drawLine(w - 28f, h - 28f, w - 28f - c, h - 28f, strokePaint)
                    canvas.drawLine(w - 28f, h - 28f, w - 28f, h - 28f - c, strokePaint)
                }
            }

            val headline = config.hookHeadline.trim()
            if (headline.isEmpty()) return

            val scalePop = when {
                p < 0.07f -> 0.72f + (p / 0.07f) * 0.33f
                p < 0.12f -> 1.05f - ((p - 0.07f) / 0.05f) * 0.05f
                else -> 1.0f
            }

            val maxBoxW = w * 0.90f
            val hPad = 42f
            val maxTextW = maxBoxW - hPad * 2f
            val fontSize = w * 0.048f
            wordPaint.textSize = fontSize

            val lines = wrapHeadlineLines(headline, wordPaint, maxTextW, maxLines = 2)
            val lineWidths = lines.map { line -> measureStyledLineWidth(line, fontSize) }
            val widestLine = lineWidths.maxOrNull() ?: (w * 0.45f)

            val boxW = (widestLine + hPad * 2f).coerceIn(w * 0.56f, maxBoxW)
            val lineHeight = fontSize * 1.36f
            val boxH = (lines.size * lineHeight) + 52f
            val topY = h * 0.056f

            val boxRect = RectF(
                (w - boxW) / 2f,
                topY,
                (w + boxW) / 2f,
                topY + boxH
            )

            canvas.save()
            canvas.scale(scalePop, scalePop, boxRect.centerX(), boxRect.centerY())

            paint.style = Paint.Style.FILL
            paint.color = Color.argb((110 * fadeOut).toInt(), 255, 42, 109)
            canvas.drawRoundRect(
                RectF(boxRect.left - 6f, boxRect.top - 4f, boxRect.right + 6f, boxRect.bottom + 14f),
                32f, 32f, paint
            )

            paint.shader = LinearGradient(
                boxRect.left, boxRect.top, boxRect.right, boxRect.bottom,
                Color.argb((246 * fadeOut).toInt(), 11, 17, 32),
                Color.argb((246 * fadeOut).toInt(), 36, 14, 44),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(boxRect, 28f, 28f, paint)
            paint.shader = null

            clipPath.reset()
            clipPath.addRoundRect(boxRect, 28f, 28f, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            val sweepProgress = ((timeMs % 1400L) / 1400f)
            val sweepX = boxRect.left - 120f + sweepProgress * (boxRect.width() + 240f)
            paint.shader = LinearGradient(
                sweepX - 90f, boxRect.top, sweepX + 90f, boxRect.bottom,
                Color.TRANSPARENT,
                Color.argb((55 * fadeOut).toInt(), 255, 255, 255),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(boxRect, paint)
            paint.shader = null
            canvas.restore()

            strokePaint.shader = LinearGradient(
                boxRect.left, boxRect.top, boxRect.right, boxRect.bottom,
                Color.argb(alpha, 255, 42, 109),
                Color.argb(alpha, 0, 240, 255),
                Shader.TileMode.CLAMP
            )
            strokePaint.strokeWidth = 4.5f
            canvas.drawRoundRect(boxRect, 28f, 28f, strokePaint)
            strokePaint.shader = null

            val badgeText = config.hookType.badgeText
            badgePaint.textSize = w * 0.029f
            val badgeW = badgePaint.measureText(badgeText) + 44f
            val badgeH = badgePaint.textSize * 1.65f
            val badgeRect = RectF(
                boxRect.centerX() - badgeW / 2f,
                boxRect.top - badgeH * 0.56f,
                boxRect.centerX() + badgeW / 2f,
                boxRect.top + badgeH * 0.44f
            )
            paint.shader = LinearGradient(
                badgeRect.left, badgeRect.top, badgeRect.right, badgeRect.bottom,
                Color.argb(alpha, 255, 42, 109),
                Color.argb(alpha, 255, 140, 0),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(badgeRect, 18f, 18f, paint)
            paint.shader = null

            badgePaint.color = Color.argb(alpha, 255, 255, 255)
            canvas.drawText(
                badgeText,
                badgeRect.centerX(),
                badgeRect.centerY() + badgePaint.textSize * 0.34f,
                badgePaint
            )

            var currentY = boxRect.top + 36f + fontSize * 0.85f
            for (i in lines.indices) {
                val line = lines[i]
                val lineW = lineWidths[i]
                drawStyledArabicLineCentered(
                    canvas = canvas,
                    line = line,
                    centerX = boxRect.centerX(),
                    baselineY = currentY,
                    totalWidth = lineW,
                    fontSize = fontSize,
                    alpha = alpha
                )
                currentY += lineHeight
            }

            canvas.restore()
        }

        private fun measureStyledLineWidth(line: String, fontSize: Float): Float {
            val styled = SmartTextEngine.tokenizeAndHighlight(line, true)
            if (styled.isEmpty()) return 0f
            val spaceW = fontSize * 0.32f
            wordPaint.textSize = fontSize
            var sum = 0f
            for (i in styled.indices) {
                sum += wordPaint.measureText(styled[i].word)
                if (i < styled.lastIndex) sum += spaceW
            }
            return sum
        }

        private fun drawStyledArabicLineCentered(
            canvas: Canvas,
            line: String,
            centerX: Float,
            baselineY: Float,
            totalWidth: Float,
            fontSize: Float,
            alpha: Int
        ) {
            val styled = SmartTextEngine.tokenizeAndHighlight(line, true)
            if (styled.isEmpty()) return
            val spaceW = fontSize * 0.32f
            wordPaint.textSize = fontSize
            var cursorRightX = centerX + totalWidth / 2f
            for (sw in styled) {
                val baseColor = try {
                    Color.parseColor(sw.colorHex)
                } catch (_: Exception) {
                    Color.WHITE
                }
                wordPaint.color = Color.argb(
                    alpha,
                    Color.red(baseColor),
                    Color.green(baseColor),
                    Color.blue(baseColor)
                )
                canvas.drawText(sw.word, cursorRightX, baselineY, wordPaint)
                cursorRightX -= (wordPaint.measureText(sw.word) + spaceW)
            }
        }

        private fun wrapHeadlineLines(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
            val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (words.isEmpty()) return emptyList()

            val lines = mutableListOf<String>()
            var currentLine = StringBuilder()

            for (word in words) {
                val candidate = if (currentLine.isEmpty()) word else "$currentLine $word"
                if (paint.measureText(candidate) <= maxWidth) {
                    currentLine = StringBuilder(candidate)
                } else {
                    if (currentLine.isNotEmpty()) {
                        lines.add(currentLine.toString())
                        if (lines.size >= maxLines) break
                    }
                    currentLine = StringBuilder(word)
                }
            }
            if (lines.size < maxLines && currentLine.isNotEmpty()) {
                lines.add(currentLine.toString())
            }
            return lines
        }

        private fun drawTransitionEffect(canvas: Canvas, timeMs: Long) {
            val w = width.toFloat()
            val h = height.toFloat()

            for (cutMs in config.transitionTimestampsMs) {
                val diff = timeMs - cutMs
                if (diff in 0L..250L) {
                    val p = (diff / 250f).coerceIn(0f, 1f)
                    val intensity = sin(p * PI).toFloat()

                    when (config.transitionIndex) {
                        0 -> {
                            paint.style = Paint.Style.FILL
                            paint.color = Color.argb((140 * intensity).toInt(), 255, 255, 255)
                            canvas.drawRect(0f, 0f, w, h, paint)
                        }
                        1 -> {
                            paint.style = Paint.Style.FILL
                            paint.color = Color.argb((145 * intensity).toInt(), 0, 240, 255)
                            canvas.drawRect(0f, h * 0.25f, w, h * 0.36f, paint)
                            paint.color = Color.argb((145 * intensity).toInt(), 255, 42, 109)
                            canvas.drawRect(0f, h * 0.62f, w, h * 0.74f, paint)
                        }
                        2 -> {
                            paint.style = Paint.Style.FILL
                            paint.color = Color.argb(230, 8, 11, 20)
                            val wipeWidth = w * intensity * 0.52f
                            canvas.drawRect(0f, 0f, wipeWidth, h, paint)
                            canvas.drawRect(w - wipeWidth, 0f, w, h, paint)
                        }
                        3 -> {
                            paint.style = Paint.Style.FILL
                            paint.color = Color.argb((210 * intensity).toInt(), 0, 0, 0)
                            canvas.drawRect(0f, 0f, w, h, paint)
                        }
                    }
                    break
                }
            }
        }

        private fun drawProActiveCaption(canvas: Canvas, timeMs: Long) {
            val active = config.captions.firstOrNull { timeMs in it.startMs..it.endMs } ?: return
            val words = active.styledWords
            if (words.isEmpty()) return

            val w = width.toFloat()
            val h = height.toFloat()

            val segDuration = (active.endMs - active.startMs).coerceAtLeast(250L)
            val elapsed = (timeMs - active.startMs).coerceAtLeast(0L)
            val segProgress = (elapsed.toFloat() / segDuration.toFloat()).coerceIn(0f, 0.999f)
            val activeWordIndex = (segProgress * words.size).toInt().coerceIn(0, words.lastIndex)

            val popScale = if (elapsed < 100L) (0.88f + (elapsed / 100f) * 0.12f) else 1.0f
            val centerY = h * 0.865f

            canvas.save()
            canvas.scale(popScale, popScale, w / 2f, centerY)

            val baseSize = w * 0.056f
            val activeSize = w * 0.064f
            val spaceW = baseSize * 0.36f

            val widths = FloatArray(words.size)
            var totalWordsWidth = 0f
            for (i in words.indices) {
                val isCurrentSpoken = (config.captionStyleIndex == 0 && i == activeWordIndex)
                wordPaint.textSize = if (isCurrentSpoken || words[i].isHighlighted) activeSize else baseSize
                widths[i] = wordPaint.measureText(words[i].word)
                totalWordsWidth += widths[i]
                if (i < words.lastIndex) totalWordsWidth += spaceW
            }

            val maxAllowedW = w * 0.88f
            val widthScale = if (totalWordsWidth > maxAllowedW) (maxAllowedW / totalWordsWidth) else 1.0f
            val finalTotalW = totalWordsWidth * widthScale

            val bgRect = RectF(
                (w - finalTotalW) / 2f - 32f,
                centerY - (activeSize * widthScale) * 0.92f,
                (w + finalTotalW) / 2f + 32f,
                centerY + (activeSize * widthScale) * 0.68f
            )

            if (config.captionStyleIndex == 1) {
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(232, 8, 12, 24)
                canvas.drawRoundRect(bgRect, 24f, 24f, paint)
                strokePaint.color = Color.argb(220, 0, 240, 255)
                strokePaint.strokeWidth = 3.5f
                canvas.drawRoundRect(bgRect, 24f, 24f, strokePaint)
            } else if (config.captionStyleIndex == 0) {
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(155, 6, 9, 18)
                canvas.drawRoundRect(bgRect, 26f, 26f, paint)
            }

            var cursorRightX = (w + finalTotalW) / 2f
            val baselineY = centerY + (baseSize * widthScale) * 0.25f

            for (i in words.indices) {
                val sw = words[i]
                val isCurrentSpoken = (config.captionStyleIndex == 0 && i == activeWordIndex)
                val wordW = widths[i] * widthScale

                if (isCurrentSpoken) {
                    val wordPill = RectF(
                        cursorRightX - wordW - 14f,
                        centerY - (activeSize * widthScale) * 0.78f,
                        cursorRightX + 14f,
                        centerY + (activeSize * widthScale) * 0.52f
                    )
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(245, 255, 42, 109)
                    canvas.drawRoundRect(wordPill, 18f, 18f, paint)
                }

                wordPaint.textSize = (if (isCurrentSpoken || sw.isHighlighted) activeSize else baseSize) * widthScale
                wordPaint.setShadowLayer(8f, 0f, 4f, Color.BLACK)
                wordPaint.color = if (isCurrentSpoken) {
                    Color.WHITE
                } else {
                    try {
                        Color.parseColor(sw.colorHex)
                    } catch (_: Exception) {
                        Color.WHITE
                    }
                }
                canvas.drawText(sw.word, cursorRightX, baselineY, wordPaint)
                wordPaint.clearShadowLayer()

                cursorRightX -= (wordW + spaceW * widthScale)
            }

            canvas.restore()
        }
    }
}
