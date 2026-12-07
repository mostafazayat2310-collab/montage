package com.automontage.pro

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(UnstableApi::class)
class SfxMixerAudioProcessor(
    private val clipOffsetMs: Long,
    private val hookSfxPcm44k: ShortArray,
    private val transitionSfxPcm44k: ShortArray,
    private val transitionTimestampsMs: List<Long>
) : BaseAudioProcessor() {

    private var processedFrameCount: Long = 0L
    private var clipOffsetFrames: Long = 0L
    private var resampledHookSfx: ShortArray = ShortArray(0)
    private var resampledTransSfx: ShortArray = ShortArray(0)
    private var triggerFramePositions: LongArray = LongArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        val targetRate = inputAudioFormat.sampleRate.coerceAtLeast(8000)
        clipOffsetFrames = (clipOffsetMs * targetRate) / 1000L
        resampledHookSfx = resampleMonoPcm(hookSfxPcm44k, 44100, targetRate)
        resampledTransSfx = resampleMonoPcm(transitionSfxPcm44k, 44100, targetRate)
        triggerFramePositions = transitionTimestampsMs
            .map { ms -> (ms * targetRate) / 1000L }
            .toLongArray()
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val bytesPerFrame = channels * 2
        val frameCount = remaining / bytesPerFrame

        val outBuffer = replaceOutputBuffer(remaining)
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        outBuffer.order(ByteOrder.LITTLE_ENDIAN)

        for (f in 0 until frameCount) {
            val globalFrame = clipOffsetFrames + processedFrameCount + f
            var sfxAdd = 0

            if (globalFrame < resampledHookSfx.size) {
                sfxAdd += resampledHookSfx[globalFrame.toInt()].toInt()
            }

            if (resampledTransSfx.isNotEmpty()) {
                for (trig in triggerFramePositions) {
                    val delta = globalFrame - trig
                    if (delta >= 0 && delta < resampledTransSfx.size) {
                        sfxAdd += resampledTransSfx[delta.toInt()].toInt()
                        break
                    }
                }
            }

            for (ch in 0 until channels) {
                val origSample = inputBuffer.short.toInt()
                val mixed = (origSample + (sfxAdd * 0.72).toInt()).coerceIn(-32767, 32767)
                outBuffer.putShort(mixed.toShort())
            }
        }

        processedFrameCount += frameCount
        outBuffer.flip()
    }

    override fun onFlush() {
        processedFrameCount = 0L
    }

    override fun onReset() {
        processedFrameCount = 0L
        resampledHookSfx = ShortArray(0)
        resampledTransSfx = ShortArray(0)
        triggerFramePositions = LongArray(0)
    }

    private fun resampleMonoPcm(src: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (src.isEmpty() || srcRate == dstRate) return src
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val newLen = (src.size / ratio).toInt().coerceAtLeast(1)
        val dst = ShortArray(newLen)
        for (i in 0 until newLen) {
            val srcIdx = (i * ratio).toInt().coerceIn(0, src.size - 1)
            dst[i] = src[srcIdx]
        }
        return dst
    }
}
