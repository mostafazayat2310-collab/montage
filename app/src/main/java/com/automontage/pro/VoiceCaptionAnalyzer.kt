package com.automontage.pro

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.sqrt

object VoiceCaptionAnalyzer {

    data class VideoAnalysisResult(
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val speechIntervalsMs: List<Pair<Long, Long>>
    )

    fun analyzeVideoAndVoice(context: Context, videoUri: Uri): VideoAnalysisResult {
        var durationMs = 10_000L
        var width = 1080
        var height = 1920
        var rotation = 0
        val speechIntervals = mutableListOf<Pair<Long, Long>>()

        try {
            val mmr = MediaMetadataRetriever()
            mmr.setDataSource(context, videoUri)
            val wStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val hStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val rotStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            val durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            if (!wStr.isNullOrBlank()) width = wStr.toIntOrNull() ?: width
            if (!hStr.isNullOrBlank()) height = hStr.toIntOrNull() ?: height
            if (!rotStr.isNullOrBlank()) rotation = rotStr.toIntOrNull() ?: 0
            if (!durStr.isNullOrBlank()) durationMs = durStr.toLongOrNull() ?: durationMs
            mmr.release()
        } catch (_: Exception) {
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, videoUri, null)
            var audioTrackIndex = -1

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    if (durationMs <= 0 && format.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                    if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (rotation == 0 && format.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = format.getInteger(MediaFormat.KEY_ROTATION)
                    }
                } else if (mime.startsWith("audio/") && audioTrackIndex == -1) {
                    audioTrackIndex = i
                    if (durationMs <= 0 && format.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                }
            }

            if (audioTrackIndex >= 0) {
                extractor.selectTrack(audioTrackIndex)
                val audioFormat = extractor.getTrackFormat(audioTrackIndex)
                val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"
                val codec = MediaCodec.createDecoderByType(mime)
                codec.configure(audioFormat, null, null, 0)
                codec.start()

                val bufferInfo = MediaCodec.BufferInfo()
                var sawInputEOS = false
                var sawOutputEOS = false
                var inSpeech = false
                var currentSpeechStart = 0L
                var lastLoudTime = 0L

                while (!sawOutputEOS) {
                    if (!sawInputEOS) {
                        val inIdx = codec.dequeueInputBuffer(5000L)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                val sampleSize = extractor.readSampleData(inBuf, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(
                                        inIdx, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    sawInputEOS = true
                                } else {
                                    val pts = extractor.sampleTime
                                    codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 5000L)
                    if (outIdx >= 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val ptsMs = bufferInfo.presentationTimeUs / 1000L
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)
                            var sumSq = 0.0
                            var count = 0
                            while (outBuf.remaining() >= 2) {
                                val s = outBuf.short.toDouble()
                                sumSq += s * s
                                count++
                            }
                            val rms = if (count > 0) sqrt(sumSq / count) else 0.0
                            val isVoiceActive = rms > 720.0

                            if (isVoiceActive) {
                                if (!inSpeech) {
                                    inSpeech = true
                                    currentSpeechStart = ptsMs
                                }
                                lastLoudTime = ptsMs
                            } else if (inSpeech && (ptsMs - lastLoudTime) > 340L) {
                                if (lastLoudTime - currentSpeechStart >= 220L) {
                                    speechIntervals.add(Pair(currentSpeechStart, lastLoudTime + 150L))
                                }
                                inSpeech = false
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            if (inSpeech) {
                                speechIntervals.add(Pair(currentSpeechStart, durationMs))
                            }
                            sawOutputEOS = true
                        }
                    }
                }
                codec.stop()
                codec.release()
            }
        } catch (_: Exception) {
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }

        val orientedWidth = if (rotation == 90 || rotation == 270) height else width
        val orientedHeight = if (rotation == 90 || rotation == 270) width else height

        if (speechIntervals.isEmpty()) {
            val step = (durationMs / 4).coerceAtLeast(1500L)
            var cur = 200L
            while (cur < durationMs) {
                val end = (cur + step - 150L).coerceAtMost(durationMs)
                speechIntervals.add(Pair(cur, end))
                cur += step
            }
        }

        return VideoAnalysisResult(
            durationMs = durationMs.coerceAtLeast(2000L),
            width = orientedWidth.coerceAtLeast(360),
            height = orientedHeight.coerceAtLeast(640),
            speechIntervalsMs = speechIntervals
        )
    }

    fun buildJumpCutClips(
        speechIntervalsMs: List<Pair<Long, Long>>,
        totalDurationMs: Long,
        preserveReverbTail: Boolean = false
    ): List<JumpCutClip> {
        if (speechIntervalsMs.isEmpty()) {
            return listOf(JumpCutClip(0L, totalDurationMs, 0L, totalDurationMs))
        }

        val endPadMs = if (preserveReverbTail) 420L else 140L

        val padded = speechIntervalsMs.map { (s, e) ->
            val start = (s - 110L).coerceAtLeast(0L)
            val end = (e + endPadMs).coerceAtMost(totalDurationMs)
            Pair(start, end.coerceAtLeast(start + 450L).coerceAtMost(totalDurationMs))
        }.sortedBy { it.first }

        val merged = mutableListOf<Pair<Long, Long>>()
        for (seg in padded) {
            if (merged.isEmpty()) {
                merged.add(seg)
            } else {
                val last = merged.last()
                if (seg.first - last.second < 350L) {
                    merged[merged.lastIndex] = Pair(last.first, maxOf(last.second, seg.second))
                } else {
                    merged.add(seg)
                }
            }
        }

        while (merged.size > 24) {
            var smallestGapIdx = 0
            var smallestGap = Long.MAX_VALUE
            for (i in 0 until merged.size - 1) {
                val gap = merged[i + 1].first - merged[i].second
                if (gap < smallestGap) {
                    smallestGap = gap
                    smallestGapIdx = i
                }
            }
            val a = merged[smallestGapIdx]
            val b = merged[smallestGapIdx + 1]
            merged[smallestGapIdx] = Pair(a.first, b.second)
            merged.removeAt(smallestGapIdx + 1)
        }

        val clips = mutableListOf<JumpCutClip>()
        var outCursor = 0L
        for ((srcStart, srcEnd) in merged) {
            val len = (srcEnd - srcStart).coerceAtLeast(450L)
            val clampedEnd = (srcStart + len).coerceAtMost(totalDurationMs)
            val actualLen = clampedEnd - srcStart
            if (actualLen >= 350L) {
                clips.add(JumpCutClip(srcStart, clampedEnd, outCursor, outCursor + actualLen))
                outCursor += actualLen
            }
        }

        return if (clips.isEmpty()) {
            listOf(JumpCutClip(0L, totalDurationMs, 0L, totalDurationMs))
        } else {
            clips
        }
    }

    fun buildAlignedCaptions(
        rawScript: String,
        speechIntervalsMs: List<Pair<Long, Long>>,
        jumpCutClips: List<JumpCutClip>,
        autoJumpCutEnabled: Boolean,
        smartHighlightEnabled: Boolean,
        totalDurationMs: Long
    ): List<CaptionSegment> {
        val clean = rawScript.trim()
        if (clean.isEmpty()) return emptyList()

        val words = clean.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()

        val chunks = mutableListOf<List<String>>()
        var idx = 0
        while (idx < words.size) {
            val endIdx = (idx + 3).coerceAtMost(words.size)
            chunks.add(words.subList(idx, endIdx))
            idx = endIdx
        }

        val activeStart: Long
        val activeEnd: Long
        if (autoJumpCutEnabled && jumpCutClips.isNotEmpty()) {
            activeStart = 120L
            activeEnd = jumpCutClips.last().outputEndMs.coerceAtLeast(1000L)
        } else {
            activeStart = speechIntervalsMs.firstOrNull()?.first ?: 200L
            activeEnd = (speechIntervalsMs.lastOrNull()?.second ?: totalDurationMs)
                .coerceAtLeast(activeStart + 1000L)
        }

        val totalSpan = (activeEnd - activeStart).coerceAtLeast(800L)
        val rawPerChunkMs = totalSpan / chunks.size

        val result = mutableListOf<CaptionSegment>()
        for (i in chunks.indices) {
            val phraseWords = chunks[i]
            val phraseText = phraseWords.joinToString(" ")
            val s = activeStart + i * rawPerChunkMs
            val naturalMaxDuration = (phraseWords.size * 580L).coerceIn(1100L, 2800L)
            val idealDuration = minOf(rawPerChunkMs - 40L, naturalMaxDuration).coerceAtLeast(350L)
            val e = (s + idealDuration).coerceAtMost(activeEnd)
            val styled = SmartTextEngine.tokenizeAndHighlight(phraseText, smartHighlightEnabled)
            result.add(CaptionSegment(s, e.coerceAtLeast(s + 250L), phraseText, styled))
        }
        return result
    }
}
