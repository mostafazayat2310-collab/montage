package com.automontage.pro

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object VideoAutoTranscriber {

    data class TranscriptionProgress(
        val partialTranscript: String,
        val currentChunk: Int,
        val totalChunks: Int
    )

    suspend fun transcribeFullVideoAudio(
        context: Context,
        videoUri: Uri,
        speechIntervalsMs: List<Pair<Long, Long>>,
        languageTag: String = "ar-EG",
        onProgress: ((TranscriptionProgress) -> Unit)? = null
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return null
        }

        val fullPcmBytes = withContext(Dispatchers.IO) {
            extract16kMonoPcmFromVideo(context, videoUri, maxDurationMs = 90_000L)
        } ?: return null

        val bytesPerMs = 32
        val totalAudioMs = fullPcmBytes.size / bytesPerMs
        if (totalAudioMs < 400) return null

        val windows = buildSpeechWindows(speechIntervalsMs, totalAudioMs.toLong(), targetWindowMs = 5500L)
        val allSentences = mutableListOf<String>()

        for ((idx, win) in windows.withIndex()) {
            val startByte = ((win.first * bytesPerMs).toInt() and 0x7FFFFFFE).coerceIn(0, fullPcmBytes.size)
            val endByte = ((win.second * bytesPerMs).toInt() and 0x7FFFFFFE).coerceIn(startByte, fullPcmBytes.size)
            if (endByte - startByte < 3200) continue

            val chunkBytes = fullPcmBytes.copyOfRange(startByte, endByte)
            val recognized = withTimeoutOrNull(9500L) {
                runSpeechRecognizerOnPcmChunk(context, chunkBytes, languageTag)
            }

            if (!recognized.isNullOrBlank()) {
                allSentences.add(recognized.trim())
                val runningText = allSentences.joinToString(" ")
                onProgress?.invoke(
                    TranscriptionProgress(
                        partialTranscript = runningText,
                        currentChunk = idx + 1,
                        totalChunks = windows.size
                    )
                )
            }

            delay(180L)
        }

        val finalResult = allSentences.joinToString(" ").trim()
        return finalResult.ifEmpty { null }
    }

    private fun buildSpeechWindows(
        speechIntervalsMs: List<Pair<Long, Long>>,
        totalAudioMs: Long,
        targetWindowMs: Long
    ): List<Pair<Long, Long>> {
        if (speechIntervalsMs.isEmpty()) {
            val list = mutableListOf<Pair<Long, Long>>()
            var cursor = 0L
            while (cursor < totalAudioMs) {
                val end = (cursor + targetWindowMs).coerceAtMost(totalAudioMs)
                list.add(Pair(cursor, end))
                cursor = end
            }
            return list
        }

        val windows = mutableListOf<Pair<Long, Long>>()
        var winStart = speechIntervalsMs.first().first.coerceAtLeast(0L)
        var winEnd = speechIntervalsMs.first().second.coerceAtMost(totalAudioMs)

        for (i in 1 until speechIntervalsMs.size) {
            val (s, e) = speechIntervalsMs[i]
            val clampedEnd = e.coerceAtMost(totalAudioMs)
            if (clampedEnd - winStart <= targetWindowMs) {
                winEnd = clampedEnd
            } else {
                if (winEnd - winStart >= 400L) {
                    windows.add(Pair(winStart, winEnd))
                }
                winStart = s.coerceAtLeast(0L)
                winEnd = clampedEnd
            }
        }
        if (winEnd - winStart >= 400L) {
            windows.add(Pair(winStart, winEnd))
        }

        val finalWindows = mutableListOf<Pair<Long, Long>>()
        for ((s, e) in windows) {
            var cur = s
            while (cur < e) {
                val nextEnd = (cur + targetWindowMs).coerceAtMost(e)
                if (nextEnd - cur >= 400L) {
                    finalWindows.add(Pair(cur, nextEnd))
                }
                cur = nextEnd
            }
        }
        return finalWindows
    }

    private suspend fun runSpeechRecognizerOnPcmChunk(
        context: Context,
        pcm16kBytes: ByteArray,
        languageTag: String
    ): String? = withContext(Dispatchers.Main) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            return@withContext null
        }

        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (_: Exception) {
            return@withContext null
        }
        val readFd = pipe[0]
        val writeFd = pipe[1]

        Thread {
            try {
                FileOutputStream(writeFd.fileDescriptor).use { out ->
                    var offset = 0
                    val chunkSize = 4096
                    while (offset < pcm16kBytes.size) {
                        val len = minOf(chunkSize, pcm16kBytes.size - offset)
                        out.write(pcm16kBytes, offset, len)
                        out.flush()
                        offset += len
                        Thread.sleep(10L)
                    }
                    val silencePad = ByteArray(14400)
                    out.write(silencePad)
                    out.flush()
                }
            } catch (_: Exception) {
            } finally {
                try {
                    writeFd.close()
                } catch (_: Exception) {
                }
            }
        }.start()

        suspendCancellableCoroutine { cont ->
            var recognizer: SpeechRecognizer? = null
            var finished = false
            var bestTranscript = ""

            fun finishOnce(result: String?) {
                if (!finished) {
                    finished = true
                    try {
                        recognizer?.destroy()
                    } catch (_: Exception) {
                    }
                    try {
                        readFd.close()
                    } catch (_: Exception) {
                    }
                    if (cont.isActive) {
                        cont.resume(result)
                    }
                }
            }

            try {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context)
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        finishOnce(bestTranscript.trim().ifEmpty { null })
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull()?.trim() ?: ""
                        if (text.length >= bestTranscript.length) {
                            bestTranscript = text
                        }
                        finishOnce(bestTranscript.trim().ifEmpty { null })
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val partial = matches?.firstOrNull()?.trim() ?: ""
                        if (partial.length > bestTranscript.length) {
                            bestTranscript = partial
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        putExtra(
                            RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,
                            AudioFormat.ENCODING_PCM_16BIT
                        )
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                    }
                }

                recognizer.startListening(intent)
            } catch (_: Exception) {
                finishOnce(null)
            }

            cont.invokeOnCancellation {
                Handler(Looper.getMainLooper()).post {
                    finishOnce(bestTranscript.trim().ifEmpty { null })
                }
            }
        }
    }

    private fun extract16kMonoPcmFromVideo(
        context: Context,
        videoUri: Uri,
        maxDurationMs: Long
    ): ByteArray? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, videoUri, null)
            var audioTrackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    break
                }
            }
            if (audioTrackIndex < 0) return null

            extractor.selectTrack(audioTrackIndex)
            val audioFormat = extractor.getTrackFormat(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"
            var srcRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44100
            }
            var srcChannels = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val monoSamples = ArrayList<Short>(16000 * 45)
            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEOS = false
            var sawOutputEOS = false

            while (!sawOutputEOS) {
                if (!sawInputEOS) {
                    val inIdx = codec.dequeueInputBuffer(5000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val ptsUs = extractor.sampleTime
                            if (sampleSize < 0 || ptsUs > maxDurationMs * 1000L) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sawInputEOS = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 5000L)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN)
                        val chCount = srcChannels.coerceAtLeast(1)
                        while (outBuf.remaining() >= chCount * 2) {
                            var sum = 0
                            for (c in 0 until chCount) {
                                sum += outBuf.short.toInt()
                            }
                            monoSamples.add((sum / chCount).toShort())
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEOS = true
                    }
                }
            }

            codec.stop()
            codec.release()

            if (monoSamples.isEmpty()) return null

            val ratio = srcRate.toDouble() / 16000.0
            val targetLen = (monoSamples.size / ratio).toInt().coerceAtLeast(1)
            val byteBuffer = ByteBuffer.allocate(targetLen * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until targetLen) {
                val srcIdx = (i * ratio).toInt().coerceIn(0, monoSamples.size - 1)
                byteBuffer.putShort(monoSamples[srcIdx])
            }
            byteBuffer.array()
        } catch (_: Exception) {
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }
}
