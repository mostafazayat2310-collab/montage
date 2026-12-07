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

        val timelineWindows = buildSpeechTimelineWindows(
            speechIntervalsMs = speechIntervalsMs,
            jumpCutClips = jumpCutClips,
            autoJumpCutEnabled = autoJumpCutEnabled,
            totalDurationMs = totalDurationMs
        )

        val totalActiveSpeechMs = timelineWindows.sumOf { (it.second - it.first).coerceAtLeast(1L) }
            .coerceAtLeast(600L)

        val chunkWeights = chunks.map { phrase ->
            phrase.sumOf { w -> (w.length.coerceAtLeast(2) + 1).toLong() }
        }
        val totalWeight = chunkWeights.sum().coerceAtLeast(1L)

        val syncLeadMs = 110L
        var cumulativeWeight = 0L
        val rawSlots = mutableListOf<Pair<Long, Long>>()

        for (i in chunks.indices) {
            val w = chunkWeights[i]
            val startActiveOffset = (cumulativeWeight * totalActiveSpeechMs) / totalWeight
            cumulativeWeight += w
            val endActiveOffset = (cumulativeWeight * totalActiveSpeechMs) / totalWeight

            val mappedStart = mapActiveOffsetToTimelineMs(startActiveOffset, timelineWindows)
            val mappedEnd = mapActiveOffsetToTimelineMs(endActiveOffset, timelineWindows)

            val adjustedStart = (mappedStart - syncLeadMs).coerceAtLeast(0L)
            val adjustedEnd = (mappedEnd - 30L).coerceAtLeast(adjustedStart + 260L)
            rawSlots.add(Pair(adjustedStart, adjustedEnd))
        }

        val result = mutableListOf<CaptionSegment>()
        for (i in chunks.indices) {
            val phraseText = chunks[i].joinToString(" ")
            val s = rawSlots[i].first
            val nextStart = if (i + 1 < rawSlots.size) rawSlots[i + 1].first - 25L else totalDurationMs
            val e = rawSlots[i].second
                .coerceAtMost(nextStart.coerceAtLeast(s + 240L))
                .coerceAtMost(totalDurationMs)
                .coerceAtLeast(s + 220L)

            val styled = SmartTextEngine.tokenizeAndHighlight(phraseText, smartHighlightEnabled)
            result.add(CaptionSegment(s, e, phraseText, styled))
        }
        return result
    }

    private fun buildSpeechTimelineWindows(
        speechIntervalsMs: List<Pair<Long, Long>>,
        jumpCutClips: List<JumpCutClip>,
        autoJumpCutEnabled: Boolean,
        totalDurationMs: Long
    ): List<Pair<Long, Long>> {
        if (autoJumpCutEnabled && jumpCutClips.isNotEmpty()) {
            return jumpCutClips.map { Pair(it.outputStartMs, it.outputEndMs) }
        }

        if (speechIntervalsMs.isNotEmpty()) {
            val filtered = speechIntervalsMs.filterIndexed { index, pair ->
                val len = pair.second - pair.first
                val isTailNoise = index == speechIntervalsMs.lastIndex &&
                    index > 0 &&
                    len < 320L &&
                    (pair.first - speechIntervalsMs[index - 1].second) > 1400L
                !isTailNoise && len >= 180L
            }
            if (filtered.isNotEmpty()) {
                return filtered.map { (s, e) ->
                    Pair(s.coerceAtLeast(0L), e.coerceAtMost(totalDurationMs))
                }
            }
        }

        return listOf(Pair(150L, totalDurationMs.coerceAtLeast(1000L)))
    }

    private fun mapActiveOffsetToTimelineMs(
        activeOffsetMs: Long,
        windows: List<Pair<Long, Long>>
    ): Long {
        var remaining = activeOffsetMs.coerceAtLeast(0L)
        for ((winStart, winEnd) in windows) {
            val span = (winEnd - winStart).coerceAtLeast(1L)
            if (remaining <= span) {
                return winStart + remaining
            }
            remaining -= span
        }
        return windows.lastOrNull()?.second ?: activeOffsetMs
    }
}
