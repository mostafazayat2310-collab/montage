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

    fun decodeSampledOverlayBitmap(context: Context, uri: Uri, maxDim: Int = 900): Bitmap? {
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
        val outWidth = if (videoWidth >= videoHeight) 1280 else 720
        val outHeight = if (videoWidth >= videoHeight) 720 else 1280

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
                    config.overlayImages.forEach { it.bitmap.recycle() }
                    onCompleted(savedPath)
                }

                override fun onError(
                    comp: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    tempOutFile.delete()
                    config.overlayImages.forEach { it.bitmap.recycle() }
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
                transitionPunch = 0.13f * sin(p * PI).toFloat()
                break
            }
        }

        val baseScale = when (config.zoomModeIndex) {
            0 -> {
                if (config.autoJumpCutEnabled && config.jumpCutClips.size > 1) {
                    val localP = (localTimeMs.toFloat() / clipDurationMs.toFloat()).coerceIn(0f, 1f)
                    if (clipIndex % 2 == 0) 1.0f + 0.18f * localP else 1.18f - 0.18f * localP
                } else {
                    val cycle = (globalTimeMs / 2800L).toInt()
                    val localP = ((globalTimeMs % 2800L) / 2800f).coerceIn(0f, 1f)
                    if (cycle % 2 == 0) 1.0f + 0.22f * localP else 1.22f - 0.22f * localP
                }
            }
            1 -> 1.0f + 0.25f * progress
            2 -> 1.25f - 0.25f * progress
            else -> 1.0f
        }

        return (baseScale + transitionPunch).coerceIn(1.0f, 1.45f)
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
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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

            if (timeMs in 0L..2800L) {
                val hookProgress = (timeMs / 2800f).coerceIn(0f, 1f)
                drawHookEffect(canvas, timeMs, hookProgress)
            }

            drawTransitionEffect(canvas, timeMs)

            if (config.captionsEnabled && config.captions.isNotEmpty()) {
                drawActiveCaption(canvas, timeMs)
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

            val enterP = (elapsed / 160f).coerceIn(0f, 1f)
            val exitP = (remaining / 160f).coerceIn(0f, 1f)
            val alphaFactor = minOf(enterP, exitP)
            val scaleFactor = 0.86f + 0.14f * enterP

            val srcW = activeImg.bitmap.width.toFloat().coerceAtLeast(1f)
            val srcH = activeImg.bitmap.height.toFloat().coerceAtLeast(1f)
            val aspect = srcW / srcH

            val targetRect = when (config.imageLayoutModeIndex) {
                1 -> {
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb((195 * alphaFactor).toInt(), 6, 10, 18)
                    canvas.drawRect(0f, 0f, w, h, paint)

                    val boxW = w * 0.90f
                    val boxH = (boxW / aspect).coerceAtMost(h * 0.56f)
                    val finalW = boxH * aspect
                    val left = (w - finalW) / 2f
                    val top = (h * 0.45f) - (boxH / 2f)
                    RectF(left, top, left + finalW, top + boxH)
                }
                2 -> {
                    val boxW = w * 0.44f
                    val boxH = (boxW / aspect).coerceAtMost(h * 0.30f)
                    val finalW = boxH * aspect
                    val right = w - 28f
                    val top = h * 0.12f
                    RectF(right - finalW, top, right, top + boxH)
                }
                else -> {
                    val boxW = w * 0.84f
                    val boxH = (boxW / aspect).coerceAtMost(h * 0.40f)
                    val finalW = boxH * aspect
                    val left = (w - finalW) / 2f
                    val top = h * 0.14f
                    RectF(left, top, left + finalW, top + boxH)
                }
            }

            canvas.save()
            canvas.scale(scaleFactor, scaleFactor, targetRect.centerX(), targetRect.centerY())

            paint.style = Paint.Style.FILL
            paint.color = Color.argb((160 * alphaFactor).toInt(), 0, 0, 0)
            val shadowRect = RectF(
                targetRect.left + 8f,
                targetRect.top + 12f,
                targetRect.right + 8f,
                targetRect.bottom + 12f
            )
            canvas.drawRoundRect(shadowRect, 24f, 24f, paint)

            clipPath.reset()
            clipPath.addRoundRect(targetRect, 22f, 22f, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            imgPaint.alpha = (255 * alphaFactor).toInt()
            canvas.drawBitmap(activeImg.bitmap, null, targetRect, imgPaint)
            canvas.restore()

            strokePaint.color = Color.argb((240 * alphaFactor).toInt(), 0, 240, 255)
            strokePaint.strokeWidth = 4.5f
            canvas.drawRoundRect(targetRect, 22f, 22f, strokePaint)

            canvas.restore()
        }

        private fun drawHookEffect(canvas: Canvas, timeMs: Long, p: Float) {
            val w = width.toFloat()
            val h = height.toFloat()
            val fadeOut = if (p > 0.75f) (1f - (p - 0.75f) / 0.25f).coerceIn(0f, 1f) else 1f
            val alpha = (255 * fadeOut).toInt()

            when (config.hookType) {
                HookType.THUNDER -> {
                    if (timeMs < 220L || (timeMs in 420L..540L)) {
                        paint.style = Paint.Style.FILL
                        paint.color = Color.argb(110, 180, 245, 255)
                        canvas.drawRect(0f, 0f, w, h, paint)
                    }
                    strokePaint.color = Color.argb(alpha, 0, 240, 255)
                    strokePaint.strokeWidth = 9f
                    val bolt = Path().apply {
                        moveTo(w * 0.62f, 0f)
                        lineTo(w * 0.44f, h * 0.22f)
                        lineTo(w * 0.56f, h * 0.25f)
                        lineTo(w * 0.36f, h * 0.52f)
                        lineTo(w * 0.48f, h * 0.54f)
                        lineTo(w * 0.28f, h * 0.80f)
                    }
                    canvas.drawPath(bolt, strokePaint)
                    strokePaint.color = Color.argb(alpha, 255, 255, 255)
                    strokePaint.strokeWidth = 4f
                    canvas.drawPath(bolt, strokePaint)
                }

                HookType.CLOUD -> {
                    val spread = p * w * 0.65f
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb((220 * fadeOut).toInt(), 235, 244, 255)
                    canvas.drawCircle(w * 0.28f - spread, h * 0.25f, w * 0.34f, paint)
                    canvas.drawCircle(w * 0.72f + spread, h * 0.28f, w * 0.36f, paint)
                    canvas.drawCircle(w * 0.22f - spread, h * 0.55f, w * 0.38f, paint)
                    canvas.drawCircle(w * 0.78f + spread, h * 0.58f, w * 0.38f, paint)
                    canvas.drawCircle(w * 0.50f, h * 0.14f - spread * 0.5f, w * 0.42f, paint)
                }

                HookType.FIRE_SHOCKWAVE -> {
                    val radius = (0.15f + p * 0.85f) * (w * 0.75f)
                    strokePaint.color = Color.argb(alpha, 255, 90, 0)
                    strokePaint.strokeWidth = 24f * (1f - p * 0.6f)
                    canvas.drawCircle(w / 2f, h / 2f, radius, strokePaint)
                    strokePaint.color = Color.argb(alpha, 255, 214, 10)
                    strokePaint.strokeWidth = 8f
                    canvas.drawCircle(w / 2f, h / 2f, radius * 0.92f, strokePaint)
                }

                HookType.CYBER_GLITCH -> {
                    paint.style = Paint.Style.FILL
                    val sliceH = h / 14f
                    for (i in 0..6) {
                        val y = ((i * 2.1f + p * 9f) % 13f) * sliceH
                        paint.color = if (i % 2 == 0) {
                            Color.argb((140 * fadeOut).toInt(), 255, 42, 109)
                        } else {
                            Color.argb((140 * fadeOut).toInt(), 0, 240, 255)
                        }
                        val offset = sin((p * 20f + i).toDouble()).toFloat() * 45f
                        canvas.drawRect(offset, y, w + offset, y + sliceH * 0.55f, paint)
                    }
                }

                HookType.CINEMA_SCOPE -> {
                    val barHeight = (h * 0.16f) * (1f - p * 0.45f)
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb((235 * fadeOut).toInt(), 5, 8, 15)
                    canvas.drawRect(0f, 0f, w, barHeight, paint)
                    canvas.drawRect(0f, h - barHeight, w, h, paint)
                }

                HookType.NEON_HUD -> {
                    val pulse = 0.75f + 0.25f * sin(p * 18.0).toFloat()
                    strokePaint.color = Color.argb((255 * fadeOut * pulse).toInt(), 0, 240, 255)
                    strokePaint.strokeWidth = 10f
                    canvas.drawRoundRect(RectF(24f, 24f, w - 24f, h - 24f), 36f, 36f, strokePaint)
                    strokePaint.color = Color.argb((220 * fadeOut).toInt(), 255, 42, 109)
                    strokePaint.strokeWidth = 5f
                    canvas.drawRoundRect(RectF(42f, 42f, w - 42f, h - 42f), 28f, 28f, strokePaint)
                }
            }

            val headline = config.hookHeadline.trim()
            if (headline.isNotEmpty()) {
                val scalePop = if (p < 0.12f) (0.6f + (p / 0.12f) * 0.45f) else 1.0f
                canvas.save()
                canvas.scale(scalePop, scalePop, w / 2f, h * 0.22f)

                textPaint.textSize = w * 0.060f
                val textWidth = textPaint.measureText(headline).coerceAtMost(w * 0.86f)
                val boxRect = RectF(
                    (w - textWidth) / 2f - 36f,
                    h * 0.17f,
                    (w + textWidth) / 2f + 36f,
                    h * 0.26f
                )

                paint.style = Paint.Style.FILL
                paint.shader = LinearGradient(
                    boxRect.left, boxRect.top, boxRect.right, boxRect.bottom,
                    Color.argb((235 * fadeOut).toInt(), 255, 42, 109),
                    Color.argb((235 * fadeOut).toInt(), 15, 23, 42),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(boxRect, 24f, 24f, paint)
                paint.shader = null

                strokePaint.color = Color.argb(alpha, 0, 240, 255)
                strokePaint.strokeWidth = 4f
                canvas.drawRoundRect(boxRect, 24f, 24f, strokePaint)

                textPaint.color = Color.argb(alpha, 255, 255, 255)
                canvas.drawText(headline, w / 2f, boxRect.centerY() + textPaint.textSize * 0.34f, textPaint)
                canvas.restore()
            }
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
                            paint.color = Color.argb((165 * intensity).toInt(), 255, 255, 255)
                            canvas.drawRect(0f, 0f, w, h, paint)
                        }
                        1 -> {
                            paint.style = Paint.Style.FILL
                            paint.color = Color.argb((155 * intensity).toInt(), 0, 240, 255)
                            canvas.drawRect(0f, h * 0.25f, w, h * 0.36f, paint)
                            paint.color = Color.argb((155 * intensity).toInt(), 255, 42, 109)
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

        private fun drawActiveCaption(canvas: Canvas, timeMs: Long) {
            val active = config.captions.firstOrNull { timeMs in it.startMs..it.endMs } ?: return
            val w = width.toFloat()
            val h = height.toFloat()

            val elapsed = (timeMs - active.startMs).coerceAtLeast(0L)
            val popScale = if (elapsed < 110L) (0.85f + (elapsed / 110f) * 0.15f) else 1.0f

            canvas.save()
            canvas.scale(popScale, popScale, w / 2f, h * 0.78f)

            val baseSize = w * 0.056f
            val hiSize = w * 0.064f
            val spaceW = baseSize * 0.34f

            val words = active.styledWords
            if (words.isEmpty()) {
                canvas.restore()
                return
            }

            var totalWordsWidth = 0f
            val widths = FloatArray(words.size)
            for (i in words.indices) {
                wordPaint.textSize = if (words[i].isHighlighted) hiSize else baseSize
                widths[i] = wordPaint.measureText(words[i].word)
                totalWordsWidth += widths[i]
                if (i < words.lastIndex) totalWordsWidth += spaceW
            }

            val clampedTotalW = totalWordsWidth.coerceAtMost(w * 0.88f)
            val bgRect = RectF(
                (w - clampedTotalW) / 2f - 32f,
                h * 0.732f,
                (w + clampedTotalW) / 2f + 32f,
                h * 0.828f
            )

            paint.style = Paint.Style.FILL
            paint.color = Color.argb(220, 10, 15, 28)
            canvas.drawRoundRect(bgRect, 22f, 22f, paint)

            strokePaint.color = Color.argb(220, 0, 240, 255)
            strokePaint.strokeWidth = 3.5f
            canvas.drawRoundRect(bgRect, 22f, 22f, strokePaint)

            var cursorRightX = (w + clampedTotalW) / 2f
            val baselineY = bgRect.centerY() + baseSize * 0.34f
            for (i in words.indices) {
                val sw = words[i]
                wordPaint.textSize = if (sw.isHighlighted) hiSize else baseSize
                wordPaint.color = try {
                    Color.parseColor(sw.colorHex)
                } catch (_: Exception) {
                    Color.WHITE
                }
                canvas.drawText(sw.word, cursorRightX, baselineY, wordPaint)
                cursorRightX -= (widths[i] + spaceW)
            }

            canvas.restore()
        }
    }
}
