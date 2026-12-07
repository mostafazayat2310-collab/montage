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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object VideoAutoTranscriber {

    /**
     * Automatically extracts the video's audio track, resamples it to 16kHz Mono 16-bit PCM,
     * and feeds it directly into Android's SpeechRecognizer (API 33+) to generate Arabic captions
     * without requiring the user to dictate manually.
     */
    suspend fun transcribeVideoAudio(
        context: Context,
        videoUri: Uri,
        languageTag: String = "ar-EG"
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return null
        }

        val pcm16kBytes = withContext(Dispatchers.IO) {
            extract16kMonoPcmFromVideo(context, videoUri, maxDurationMs = 55_000L)
        } ?: return null

        if (pcm16kBytes.size < 3200) return null

        return withTimeoutOrNull(25_000L) {
            runSpeechRecognizerOnPcmPipe(context, pcm16kBytes, languageTag)
        }
    }

    private suspend fun runSpeechRecognizerOnPcmPipe(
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

        // Stream PCM audio into writeFd on background thread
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
                        Thread.sleep(15L)
                    }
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
            val collectedParts = mutableListOf<String>()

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
                        val combined = collectedParts.joinToString(" ").trim()
                        finishOnce(combined.ifEmpty { null })
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull()?.trim() ?: ""
                        if (text.isNotEmpty()) {
                            collectedParts.add(text)
                        }
                        val combined = collectedParts.joinToString(" ").trim()
                        finishOnce(combined.ifEmpty { null })
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val partial = matches?.firstOrNull()?.trim() ?: ""
                        if (partial.isNotEmpty() && collectedParts.isEmpty()) {
                            // Keep latest partial as fallback if final times out
                            collectedParts.add(partial)
                        } else if (partial.isNotEmpty() && collectedParts.size == 1) {
                            collectedParts[0] = partial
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
                    finishOnce(null)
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

            val monoSamples = ArrayList<Short>(16000 * 30)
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

            // Resample to 16000Hz mono 16-bit little-endian byte array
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
