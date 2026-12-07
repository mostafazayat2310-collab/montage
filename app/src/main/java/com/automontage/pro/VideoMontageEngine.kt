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

            if (timeMs in 0L..2900L) {
                val hookProgress = (timeMs / 2900f).coerceIn(0f, 1f)
                drawHookEffect(canvas, timeMs, hookProgress)
            }

            drawTransitionEffect(canvas, timeMs)

            if (config.captionsEnabled && config.captions.isNotEmpty()) {
                drawActiveCaption(canvas, timeMs)
            }

            return bmp
        }

        /**
         * Renders explanatory overlay images in a high-clarity, wide showcase frame
         * completely clear of the speaker's face, with subtle Ken Burns zoom & frosted backdrop.
         */
        private fun drawOverlayImages(canvas: Canvas, timeMs: Long) {
            val activeImg = config.overlayImages.lastOrNull { timeMs in it.startMs..it.endMs } ?: return
            if (activeImg.bitmap.isRecycled) return

            val w = width.toFloat()
            val h = height.toFloat()
            val elapsed = (timeMs - activeImg.startMs).coerceAtLeast(0L)
            val remaining = (activeImg.endMs - timeMs).coerceAtLeast(0L)
            val totalDur = (activeImg.endMs - activeImg.startMs).coerceAtLeast(300L)

            val enterP = (elapsed / 200f).coerceIn(0f, 1f)
            val exitP = (remaining / 180f).coerceIn(0f, 1f)
            val alphaFactor = minOf(enterP, exitP)
            val lifeProgress = (elapsed.toFloat() / totalDur.toFloat()).coerceIn(0f, 1f)

            val slideOffsetY = (1f - enterP) * -36f
            val kenBurnsScale = 1.0f + 0.06f * lifeProgress

            val srcW = activeImg.bitmap.width.toFloat().coerceAtLeast(1f)
            val srcH = activeImg.bitmap.height.toFloat().coerceAtLeast(1f)
            val aspect = srcW / srcH

            val frameRect = when (config.imageLayoutModeIndex) {
                1 -> {
                    // Full-Screen B-Roll Cutaway with dark studio backdrop
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb((215 * alphaFactor).toInt(), 6, 10, 18)
                    canvas.drawRect(0f, 0f, w, h, paint)
                    RectF(w * 0.05f, h * 0.14f, w * 0.95f, h * 0.72f)
                }
                2 -> {
                    // Floating Top-Right Corner Card
                    RectF(w * 0.44f, h * 0.05f, w * 0.95f, h * 0.33f)
                }
                else -> {
                    // Mode 0 (Default): Large Upper Showcase Card above speaker's face
                    RectF(w * 0.06f, h * 0.045f, w * 0.94f, h * 0.37f)
                }
            }

            canvas.save()
            canvas.translate(0f, slideOffsetY)

            // Drop shadow behind showcase card
            paint.style = Paint.Style.FILL
            paint.color = Color.argb((185 * alphaFactor).toInt(), 0, 0, 0)
            val shadowRect = RectF(
                frameRect.left + 6f,
                frameRect.top + 12f,
                frameRect.right + 6f,
                frameRect.bottom + 12f
            )
            canvas.drawRoundRect(shadowRect, 26f, 26f, paint)

            // Frosted dark glass card container (so narrow screenshots look sleek & framed)
            clipPath.reset()
            clipPath.addRoundRect(frameRect, 24f, 24f, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)

            paint.style = Paint.Style.FILL
            paint.color = Color.argb((240 * alphaFactor).toInt(), 12, 18, 34)
            canvas.drawRect(frameRect, paint)

            // Fit the image cleanly inside frameRect at full clarity without cropping text
            val availW = frameRect.width() - 16f
            val availH = frameRect.height() - 16f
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

            // Crisp neon cyan + gold accent border around the showcase card
            strokePaint.color = Color.argb((245 * alphaFactor).toInt(), 0, 240, 255)
            strokePaint.strokeWidth = 4.5f
            canvas.drawRoundRect(frameRect, 24f, 24f, strokePaint)

            canvas.restore()
        }

        /**
         * Renders non-obstructive visual hooks framing the screen edges and a clean,
         * auto-wrapped multi-line headline pill in the top safe zone above the speaker's head.
         */
        private fun drawHookEffect(canvas: Canvas, timeMs: Long, p: Float) {
            val w = width.toFloat()
            val h = height.toFloat()
            val fadeOut = if (p > 0.78f) (1f - (p - 0.78f) / 0.22f).coerceIn(0f, 1f) else 1f
            val alpha = (255 * fadeOut).toInt()

            when (config.hookType) {
                HookType.THUNDER -> {
                    if (timeMs < 160L) {
                        paint.style = Paint.Style.FILL
                        paint.color = Color.argb(85, 180, 245, 255)
                        canvas.drawRect(0f, 0f, w, h, paint)
                    }
                    strokePaint.color = Color.argb(alpha, 0, 240, 255)
                    strokePaint.strokeWidth = 7f
                    val leftBolt = Path().apply {
                        moveTo(w * 0.14f, 0f)
                        lineTo(w * 0.06f, h * 0.14f)
                        lineTo(w * 0.13f, h * 0.16f)
                        lineTo(w * 0.05f, h * 0.30f)
                    }
                    val rightBolt = Path().apply {
                        moveTo(w * 0.86f, 0f)
                        lineTo(w * 0.94f, h * 0.14f)
                        lineTo(w * 0.87f, h * 0.16f)
                        lineTo(w * 0.95f, h * 0.30f)
                    }
                    canvas.drawPath(leftBolt, strokePaint)
                    canvas.drawPath(rightBolt, strokePaint)
                }

                HookType.CLOUD -> {
                    val spread = p * w * 0.55f
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb((190 * fadeOut).toInt(), 230, 242, 255)
                    canvas.drawCircle(w * 0.15f - spread, h * 0.08f, w * 0.28f, paint)
                    canvas.drawCircle(w * 0.85f + spread, h * 0.08f, w * 0.28f, paint)
                    canvas.drawCircle(w * 0.50f, h * 0.02f - spread * 0.4f, w * 0.36f, paint)
                }

                HookType.FIRE_SHOCKWAVE -> {
                    val pulse = 0.85f + 0.15f * sin(p * 14.0).toFloat()
                    strokePaint.color = Color.argb((235 * fadeOut * pulse).toInt(), 255, 110, 0)
                    strokePaint.strokeWidth = 10f
                    canvas.drawRoundRect(RectF(14f, 14f, w - 14f, h - 14f), 32f, 32f, strokePaint)
                    strokePaint.color = Color.argb((200 * fadeOut).toInt(), 255, 214, 10)
                    strokePaint.strokeWidth = 4f
                    canvas.drawRoundRect(RectF(26f, 26f, w - 26f, h - 26f), 26f, 26f, strokePaint)
                }

                HookType.CYBER_GLITCH -> {
                    paint.style = Paint.Style.FILL
                    val offset = sin((p * 24f).toDouble()).toFloat() * 26f
                    paint.color = Color.argb((180 * fadeOut).toInt(), 0, 240, 255)
                    canvas.drawRect(0f, 0f, w * 0.65f + offset, 14f, paint)
                    paint.color = Color.argb((180 * fadeOut).toInt(), 255, 42, 109)
                    canvas.drawRect(w * 0.35f + offset, h - 14f, w, h, paint)
                }

                HookType.CINEMA_SCOPE -> {
                    val barHeight = (h * 0.075f) * (1f - p * 0.35f)
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb((230 * fadeOut).toInt(), 5, 8, 15)
                    canvas.drawRect(0f, 0f, w, barHeight, paint)
                    canvas.drawRect(0f, h - barHeight, w, h, paint)
                }

                HookType.NEON_HUD -> {
                    val pulse = 0.78f + 0.22f * sin(p * 16.0).toFloat()
                    strokePaint.color = Color.argb((245 * fadeOut * pulse).toInt(), 0, 240, 255)
                    strokePaint.strokeWidth = 8f
                    val corner = 64f
                    // Top-left bracket
                    canvas.drawLine(24f, 24f, 24f + corner, 24f, strokePaint)
                    canvas.drawLine(24f, 24f, 24f, 24f + corner, strokePaint)
                    // Top-right bracket
                    canvas.drawLine(w - 24f, 24f, w - 24f - corner, 24f, strokePaint)
                    canvas.drawLine(w - 24f, 24f, w - 24f, 24f + corner, strokePaint)
                    // Bottom-left bracket
                    canvas.drawLine(24f, h - 24f, 24f + corner, h - 24f, strokePaint)
                    canvas.drawLine(24f, h - 24f, 24f, h - 24f - corner, strokePaint)
                    // Bottom-right bracket
                    canvas.drawLine(w - 24f, h - 24f, w - 24f - corner, h - 24f, strokePaint)
                    canvas.drawLine(w - 24f, h - 24f, w - 24f, h - 24f - corner, strokePaint)
                }
            }

            val headline = config.hookHeadline.trim()
            if (headline.isNotEmpty()) {
                val scalePop = if (p < 0.09f) (0.72f + (p / 0.09f) * 0.30f) else 1.0f
                val maxBoxW = w * 0.88f
                val horizontalPad = 34f
                val maxTextW = maxBoxW - (horizontalPad * 2f)

                textPaint.textSize = w * 0.050f
                val lines = wrapTextLines(headline, textPaint, maxTextW, maxLines = 2)
                val lineHeight = textPaint.textSize * 1.32f
                val widestLine = lines.maxOfOrNull { textPaint.measureText(it) } ?: (w * 0.4f)

                val boxW = (widestLine + horizontalPad * 2f).coerceIn(w * 0.46f, maxBoxW)
                val boxH = (lines.size * lineHeight) + 34f
                val topY = h * 0.048f

                val boxRect = RectF(
                    (w - boxW) / 2f,
                    topY,
                    (w + boxW) / 2f,
                    topY + boxH
                )

                canvas.save()
                canvas.scale(scalePop, scalePop, boxRect.centerX(), boxRect.centerY())

                // Soft shadow behind hook card
                paint.style = Paint.Style.FILL
                paint.color = Color.argb((170 * fadeOut).toInt(), 0, 0, 0)
                canvas.drawRoundRect(
                    RectF(boxRect.left + 4f, boxRect.top + 8f, boxRect.right + 4f, boxRect.bottom + 8f),
                    24f, 24f, paint
                )

                // Sleek dark-navy & crimson gradient pill card
                paint.shader = LinearGradient(
                    boxRect.left, boxRect.top, boxRect.right, boxRect.bottom,
                    Color.argb((240 * fadeOut).toInt(), 15, 23, 42),
                    Color.argb((240 * fadeOut).toInt(), 42, 16, 46),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(boxRect, 24f, 24f, paint)
                paint.shader = null

                // Glowing border
                strokePaint.color = Color.argb(alpha, 0, 240, 255)
                strokePaint.strokeWidth = 3.5f
                canvas.drawRoundRect(boxRect, 24f, 24f, strokePaint)

                // Draw each wrapped line cleanly centered inside boxRect
                textPaint.color = Color.argb(alpha, 255, 255, 255)
                var currentY = boxRect.top + 22f + textPaint.textSize * 0.85f
                for (line in lines) {
                    canvas.drawText(line, boxRect.centerX(), currentY, textPaint)
                    currentY += lineHeight
                }

                canvas.restore()
            }
        }

        private fun wrapTextLines(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
            val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (words.isEmpty()) return emptyList()

            val lines = mutableListOf<String>()
            var currentLine = StringBuilder()

            for (word in words) {
                val candidate = if (currentLine.isEmpty()) word else "${currentLine} $word"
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
                            paint.color = Color.argb((150 * intensity).toInt(), 255, 255, 255)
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

        private fun drawActiveCaption(canvas: Canvas, timeMs: Long) {
            val active = config.captions.firstOrNull { timeMs in it.startMs..it.endMs } ?: return
            val w = width.toFloat()
            val h = height.toFloat()

            val elapsed = (timeMs - active.startMs).coerceAtLeast(0L)
            val popScale = if (elapsed < 110L) (0.86f + (elapsed / 110f) * 0.14f) else 1.0f

            canvas.save()
            canvas.scale(popScale, popScale, w / 2f, h * 0.80f)

            val baseSize = w * 0.054f
            val hiSize = w * 0.062f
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

            // Auto-scale down slightly if a 3-word phrase is extra wide so it never overflows
            val maxAllowedW = w * 0.86f
            val widthScale = if (totalWordsWidth > maxAllowedW) (maxAllowedW / totalWordsWidth) else 1.0f
            val finalTotalW = totalWordsWidth * widthScale

            val bgRect = RectF(
                (w - finalTotalW) / 2f - 28f,
                h * 0.752f,
                (w + finalTotalW) / 2f + 28f,
                h * 0.848f
            )

            paint.style = Paint.Style.FILL
            paint.color = Color.argb(232, 8, 12, 24)
            canvas.drawRoundRect(bgRect, 22f, 22f, paint)

            strokePaint.color = Color.argb(225, 0, 240, 255)
            strokePaint.strokeWidth = 3.5f
            canvas.drawRoundRect(bgRect, 22f, 22f, strokePaint)

            var cursorRightX = (w + finalTotalW) / 2f
            val baselineY = bgRect.centerY() + (baseSize * widthScale) * 0.34f
            for (i in words.indices) {
                val sw = words[i]
                wordPaint.textSize = (if (sw.isHighlighted) hiSize else baseSize) * widthScale
                wordPaint.color = try {
                    Color.parseColor(sw.colorHex)
                } catch (_: Exception) {
                    Color.WHITE
                }
                canvas.drawText(sw.word, cursorRightX, baselineY, wordPaint)
                cursorRightX -= (widths[i] + spaceW) * widthScale
            }

            canvas.restore()
        }
    }
}
