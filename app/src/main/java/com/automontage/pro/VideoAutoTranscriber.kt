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
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.math.abs

data class TranscriptionProgress(
    val currentChunk: Int,
    val totalChunks: Int,
    val partialTranscript: String
)

object VideoAutoTranscriber {

    private const val TARGET_SAMPLE_RATE = 16000
    private const val BYTES_PER_SAMPLE = 2
    private const val BYTES_PER_SECOND = TARGET_SAMPLE_RATE * BYTES_PER_SAMPLE

    suspend fun transcribeFullVideoAudio(
        context: Context,
        videoUri: Uri,
        speechIntervalsMs: List<Pair<Long, Long>> = emptyList(),
        languageTag: String = "ar-EG",
        onProgress: ((TranscriptionProgress) -> Unit)? = null
    ): String? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return@withContext null
        }

        val fullPcm16k = extractAndNormalize16kMonoPcm(context, videoUri)
        if (fullPcm16k.isEmpty()) return@withContext null

        val chunks = buildMacroAudioChunks(fullPcm16k, speechIntervalsMs)
        if (chunks.isEmpty()) return@withContext null

        val fullTranscript = StringBuilder()

        for ((index, chunkPcm) in chunks.withIndex()) {
            var chunkText = transcribeChunkWithRetry(context, chunkPcm, languageTag)
            if (chunkText.isNotBlank()) {
                if (fullTranscript.isNotEmpty()) fullTranscript.append(" ")
                fullTranscript.append(chunkText.trim())
            }

            val currentText = fullTranscript.toString()
            withContext(Dispatchers.Main) {
                onProgress?.invoke(
                    TranscriptionProgress(
                        currentChunk = index + 1,
                        totalChunks = chunks.size,
                        partialTranscript = currentText
                    )
                )
            }

            if (index < chunks.lastIndex) {
                delay(450L)
            }
        }

        fullTranscript.toString().trim().ifEmpty { null }
    }

    private fun buildMacroAudioChunks(
        fullPcm: ByteArray,
        speechIntervalsMs: List<Pair<Long, Long>>
    ): List<ByteArray> {
        val totalDurationMs = (fullPcm.size.toLong() * 1000L) / BYTES_PER_SECOND
        if (totalDurationMs <= 0L) return emptyList()

        val macroRanges = mutableListOf<Pair<Long, Long>>()

        if (speechIntervalsMs.isNotEmpty()) {
            val sorted = speechIntervalsMs.sortedBy { it.first }
            var curStart = (sorted.first().first - 250L).coerceAtLeast(0L)
            var curEnd = (sorted.first().second + 350L).coerceAtMost(totalDurationMs)

            for (i in 1 until sorted.size) {
                val nextStart = (sorted[i].first - 200L).coerceAtLeast(0L)
                val nextEnd = (sorted[i].second + 350L).coerceAtMost(totalDurationMs)
                val mergedLength = nextEnd - curStart
                val gap = nextStart - curEnd

                if (gap <= 2400L && mergedLength <= 9500L) {
                    curEnd = maxOf(curEnd, nextEnd)
                } else {
                    macroRanges.add(Pair(curStart, curEnd))
                    curStart = nextStart
                    curEnd = nextEnd
                }
            }
            macroRanges.add(Pair(curStart, curEnd))
        } else {
            var pos = 0L
            while (pos < totalDurationMs) {
                val end = (pos + 8500L).coerceAtMost(totalDurationMs)
                macroRanges.add(Pair(pos, end))
                pos = end
            }
        }

        val finalChunks = mutableListOf<ByteArray>()
        for ((startMs, endMs) in macroRanges) {
            var subStart = startMs
            while (subStart < endMs) {
                val subEnd = (subStart + 9500L).coerceAtMost(endMs)
                if (subEnd - subStart >= 450L) {
                    var startByte = ((subStart * BYTES_PER_SECOND) / 1000L).toInt()
                    var endByte = ((subEnd * BYTES_PER_SECOND) / 1000L).toInt()
                    if (startByte % 2 != 0) startByte--
                    if (endByte % 2 != 0) endByte--
                    startByte = startByte.coerceIn(0, fullPcm.size)
                    endByte = endByte.coerceIn(startByte, fullPcm.size)
                    if (endByte - startByte >= 3200) {
                        finalChunks.add(fullPcm.copyOfRange(startByte, endByte))
                    }
                }
                subStart = subEnd
            }
        }

        return finalChunks
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun transcribeChunkWithRetry(
        context: Context,
        chunkPcm: ByteArray,
        languageTag: String
    ): String {
        val firstAttempt = transcribeSingleChunk(context, chunkPcm, languageTag)
        if (firstAttempt.text.isNotBlank()) {
            return firstAttempt.text
        }
        if (firstAttempt.errorCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
            firstAttempt.errorCode == SpeechRecognizer.ERROR_CLIENT
        ) {
            delay(850L)
            return transcribeSingleChunk(context, chunkPcm, languageTag).text
        }
        return ""
    }

    private data class ChunkRecognitionOutcome(
        val text: String,
        val errorCode: Int = 0
    )

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun transcribeSingleChunk(
        context: Context,
        chunkPcm: ByteArray,
        languageTag: String
    ): ChunkRecognitionOutcome = withContext(Dispatchers.Main) {
        val result = withTimeoutOrNull(18_000L) {
            val pipe = ParcelFileDescriptor.createPipe()
            val readFd = pipe[0]
            val writeFd = pipe[1]

            val writerJob = CoroutineScope(Dispatchers.IO).launch {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { out ->
                        val stepBytes = 3200 // 100ms of 16kHz 16-bit mono PCM
                        var offset = 0
                        while (offset < chunkPcm.size) {
                            val len = minOf(stepBytes, chunkPcm.size - offset)
                            out.write(chunkPcm, offset, len)
                            out.flush()
                            offset += len
                            delay(45L)
                        }
                        // Trailing 1.2s silence so SpeechRecognizer flushes final words cleanly
                        val trailingSilence = ByteArray(BYTES_PER_SECOND + (BYTES_PER_SECOND / 5))
                        out.write(trailingSilence)
                        out.flush()
                        delay(250L)
                    }
                } catch (_: Exception) {
                    try {
                        writeFd.close()
                    } catch (_: Exception) {
                    }
                }
            }

            suspendCancellableCoroutine { continuation ->
                val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
                var bestPartial = ""
                var completed = false

                fun completeOnce(outcome: ChunkRecognitionOutcome) {
                    if (completed) return
                    completed = true
                    writerJob.cancel()
                    try {
                        recognizer.destroy()
                    } catch (_: Exception) {
                    }
                    try {
                        readFd.close()
                    } catch (_: Exception) {
                    }
                    if (continuation.isActive) {
                        continuation.resume(outcome)
                    }
                }

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val candidate = matches?.firstOrNull()?.trim().orEmpty()
                        if (candidate.length >= bestPartial.length) {
                            bestPartial = candidate
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val finalStr = matches?.firstOrNull()?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: bestPartial
                        completeOnce(ChunkRecognitionOutcome(text = finalStr, errorCode = 0))
                    }

                    override fun onError(error: Int) {
                        completeOnce(ChunkRecognitionOutcome(text = bestPartial, errorCode = error))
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
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, TARGET_SAMPLE_RATE)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(
                        RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                        1500L
                    )
                }

                continuation.invokeOnCancellation {
                    completeOnce(ChunkRecognitionOutcome(text = bestPartial, errorCode = -1))
                }

                try {
                    recognizer.startListening(intent)
                } catch (_: Exception) {
                    completeOnce(ChunkRecognitionOutcome(text = bestPartial, errorCode = -2))
                }
            }
        }

        result ?: ChunkRecognitionOutcome(text = "", errorCode = -3)
    }

    private fun extractAndNormalize16kMonoPcm(context: Context, videoUri: Uri): ByteArray {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, videoUri, null)
            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }

            if (audioTrackIndex < 0 || inputFormat == null) return ByteArray(0)

            extractor.selectTrack(audioTrackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return ByteArray(0)
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val decodedStream = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEOS = false
            var sawOutputEOS = false

            while (!sawOutputEOS) {
                if (!sawInputEOS) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sawInputEOS = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        val chunk = ByteArray(bufferInfo.size)
                        outBuf.position(bufferInfo.offset)
                        outBuf.get(chunk)
                        decodedStream.write(chunk)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEOS = true
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val newFmt = codec.outputFormat
                    if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channelCount = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                }
            }

            codec.stop()
            codec.release()

            return resampleAndBoostTo16kMono(decodedStream.toByteArray(), sampleRate, channelCount)
        } catch (_: Exception) {
            return ByteArray(0)
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun resampleAndBoostTo16kMono(
        rawPcm: ByteArray,
        srcSampleRate: Int,
        channelCount: Int
    ): ByteArray {
        if (rawPcm.isEmpty() || channelCount <= 0 || srcSampleRate <= 0) return ByteArray(0)

        val shortBuf = ByteBuffer.wrap(rawPcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val totalFrames = shortBuf.limit() / channelCount
        if (totalFrames == 0) return ByteArray(0)

        val mono = FloatArray(totalFrames)
        var maxPeak = 1f
        for (f in 0 until totalFrames) {
            var sum = 0f
            for (ch in 0 until channelCount) {
                sum += shortBuf.get(f * channelCount + ch)
            }
            val avg = sum / channelCount
            mono[f] = avg
            val absVal = abs(avg)
            if (absVal > maxPeak) maxPeak = absVal
        }

        // Normalize quiet speech so SpeechRecognizer picks up every word clearly
        val gain = (24000f / maxPeak).coerceIn(1.0f, 4.5f)

        val ratio = srcSampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val outFrames = (totalFrames / ratio).toInt()
        if (outFrames <= 0) return ByteArray(0)

        val outBuffer = ByteBuffer.allocate(outFrames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outFrames) {
            val srcPos = i * ratio
            val idx = srcPos.toInt()
            val frac = (srcPos - idx).toFloat()
            val s1 = mono[idx]
            val s2 = if (idx + 1 < totalFrames) mono[idx + 1] else s1
            val sample = ((s1 + frac * (s2 - s1)) * gain).toInt().coerceIn(-32768, 32767)
            outBuffer.putShort(sample.toShort())
        }
        return outBuffer.array()
    }
}
