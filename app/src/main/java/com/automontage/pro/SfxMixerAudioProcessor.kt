package com.automontage.pro

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs

@OptIn(UnstableApi::class)
class SfxMixerAudioProcessor(
    private val clipOffsetMs: Long,
    private val noiseReductionEnabled: Boolean,
    private val cathedralReverbEnabled: Boolean,
    private val hookSfxPcm44k: ShortArray,
    private val transitionSfxPcm44k: ShortArray,
    private val transitionTimestampsMs: List<Long>
) : BaseAudioProcessor() {

    private var processedFrameCount: Long = 0L
    private var clipOffsetFrames: Long = 0L
    private var resampledHookSfx: ShortArray = ShortArray(0)
    private var resampledTransSfx: ShortArray = ShortArray(0)
    private var triggerFramePositions: LongArray = LongArray(0)

    private var dspChain: VocalStudioDsp? = null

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

        dspChain = VocalStudioDsp(
            sampleRate = targetRate,
            noiseReductionEnabled = noiseReductionEnabled,
            cathedralReverbEnabled = cathedralReverbEnabled
        )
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

        val frameSamples = DoubleArray(channels)
        val activeDsp = dspChain

        for (f in 0 until frameCount) {
            val globalFrame = clipOffsetFrames + processedFrameCount + f

            var monoSum = 0.0
            for (ch in 0 until channels) {
                val s = inputBuffer.short.toDouble()
                frameSamples[ch] = s
                monoSum += s
            }
            val monoIn = monoSum / channels

            val processedStereo = if (activeDsp != null && (noiseReductionEnabled || cathedralReverbEnabled)) {
                activeDsp.processFrame(monoIn)
            } else {
                Pair(monoIn, monoIn)
            }

            var sfxAdd = 0.0
            if (globalFrame < resampledHookSfx.size) {
                sfxAdd += resampledHookSfx[globalFrame.toInt()].toDouble()
            }
            if (resampledTransSfx.isNotEmpty()) {
                for (trig in triggerFramePositions) {
                    val delta = globalFrame - trig
                    if (delta >= 0 && delta < resampledTransSfx.size) {
                        sfxAdd += resampledTransSfx[delta.toInt()].toDouble()
                        break
                    }
                }
            }

            for (ch in 0 until channels) {
                val vocalOut = if (noiseReductionEnabled || cathedralReverbEnabled) {
                    if (ch % 2 == 0) processedStereo.first else processedStereo.second
                } else {
                    frameSamples[ch]
                }
                val finalSample = (vocalOut + sfxAdd * 0.72).toInt().coerceIn(-32767, 32767)
                outBuffer.putShort(finalSample.toShort())
            }
        }

        processedFrameCount += frameCount
        outBuffer.flip()
    }

    override fun onFlush() {
        processedFrameCount = 0L
        dspChain?.reset()
    }

    override fun onReset() {
        processedFrameCount = 0L
        resampledHookSfx = ShortArray(0)
        resampledTransSfx = ShortArray(0)
        triggerFramePositions = LongArray(0)
        dspChain = null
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

    companion object {
        fun processSingleBlockForPreview(
            inputMono: ShortArray,
            sampleRate: Int,
            noiseReductionEnabled: Boolean,
            cathedralReverbEnabled: Boolean
        ): ShortArray {
            val dsp = VocalStudioDsp(
                sampleRate = sampleRate,
                noiseReductionEnabled = noiseReductionEnabled,
                cathedralReverbEnabled = cathedralReverbEnabled
            )
            val out = ShortArray(inputMono.size)
            for (i in inputMono.indices) {
                val stereo = dsp.processFrame(inputMono[i].toDouble())
                val mono = ((stereo.first + stereo.second) * 0.5).toInt().coerceIn(-32767, 32767)
                out[i] = mono.toShort()
            }
            return out
        }
    }

    private class VocalStudioDsp(
        sampleRate: Int,
        private val noiseReductionEnabled: Boolean,
        private val cathedralReverbEnabled: Boolean
    ) {
        private val hpAlpha: Double
        private val lpAlpha: Double
        private var hpPrevIn = 0.0
        private var hpPrevOut = 0.0
        private var lpPrevOut = 0.0
        private var rmsEnvelope = 0.0
        private var noiseFloorEstimate = 420.0
        private var gateGain = 1.0

        private val preDelayBuf: DoubleArray
        private var preDelayIdx = 0

        private val combBuffersL: Array<DoubleArray>
        private val combBuffersR: Array<DoubleArray>
        private val combIndicesL = IntArray(4)
        private val combIndicesR = IntArray(4)
        private val combFilterStoreL = DoubleArray(4)
        private val combFilterStoreR = DoubleArray(4)

        private val allPassBuffersL: Array<DoubleArray>
        private val allPassBuffersR: Array<DoubleArray>
        private val allPassIndicesL = IntArray(2)
        private val allPassIndicesR = IntArray(2)

        private val combFeedback = 0.855
        private val combDamping = 0.28
        private val allPassFeedback = 0.50

        init {
            val dt = 1.0 / sampleRate.toDouble()
            val rcHigh = 1.0 / (2.0 * PI * 85.0)
            hpAlpha = rcHigh / (rcHigh + dt)

            val rcLow = 1.0 / (2.0 * PI * 9200.0)
            lpAlpha = dt / (rcLow + dt)

            val scale = sampleRate.toDouble() / 44100.0
            val preDelayLen = (0.028 * sampleRate).toInt().coerceAtLeast(16)
            preDelayBuf = DoubleArray(preDelayLen)

            val baseCombs = intArrayOf(1557, 1617, 1491, 1422)
            val stereoSpread = (23 * scale).toInt().coerceAtLeast(5)
            combBuffersL = Array(4) { i ->
                DoubleArray((baseCombs[i] * scale).toInt().coerceAtLeast(32))
            }
            combBuffersR = Array(4) { i ->
                DoubleArray((baseCombs[i] * scale).toInt().coerceAtLeast(32) + stereoSpread)
            }

            val baseAllPass = intArrayOf(556, 441)
            allPassBuffersL = Array(2) { i ->
                DoubleArray((baseAllPass[i] * scale).toInt().coerceAtLeast(16))
            }
            allPassBuffersR = Array(2) { i ->
                DoubleArray((baseAllPass[i] * scale).toInt().coerceAtLeast(16) + stereoSpread)
            }
        }

        fun reset() {
            hpPrevIn = 0.0
            hpPrevOut = 0.0
            lpPrevOut = 0.0
            rmsEnvelope = 0.0
            noiseFloorEstimate = 420.0
            gateGain = 1.0
            preDelayBuf.fill(0.0)
            preDelayIdx = 0
            for (i in 0..3) {
                combBuffersL[i].fill(0.0)
                combBuffersR[i].fill(0.0)
                combIndicesL[i] = 0
                combIndicesR[i] = 0
                combFilterStoreL[i] = 0.0
                combFilterStoreR[i] = 0.0
            }
            for (i in 0..1) {
                allPassBuffersL[i].fill(0.0)
                allPassBuffersR[i].fill(0.0)
                allPassIndicesL[i] = 0
                allPassIndicesR[i] = 0
            }
        }

        fun processFrame(inputSample: Double): Pair<Double, Double> {
            var signal = inputSample

            if (noiseReductionEnabled) {
                val hpOut = hpAlpha * (hpPrevOut + signal - hpPrevIn)
                hpPrevIn = signal
                hpPrevOut = hpOut

                val lpOut = lpPrevOut + lpAlpha * (hpOut - lpPrevOut)
                lpPrevOut = lpOut

                val level = abs(lpOut)
                rmsEnvelope = if (level > rmsEnvelope) {
                    0.85 * rmsEnvelope + 0.15 * level
                } else {
                    0.996 * rmsEnvelope + 0.004 * level
                }

                if (rmsEnvelope < noiseFloorEstimate) {
                    noiseFloorEstimate = 0.995 * noiseFloorEstimate + 0.005 * rmsEnvelope
                } else {
                    noiseFloorEstimate = 0.99992 * noiseFloorEstimate + 0.00008 * rmsEnvelope
                }

                val threshold = (noiseFloorEstimate * 1.95).coerceIn(320.0, 1450.0)
                val targetGain = if (rmsEnvelope >= threshold) {
                    1.14
                } else {
                    val ratio = (rmsEnvelope / threshold).coerceIn(0.0, 1.0)
                    0.05 + 0.95 * (ratio * ratio)
                }

                gateGain = if (targetGain > gateGain) {
                    0.90 * gateGain + 0.10 * targetGain
                } else {
                    0.992 * gateGain + 0.008 * targetGain
                }

                signal = lpOut * gateGain
            }

            if (cathedralReverbEnabled) {
                val delayedInput = preDelayBuf[preDelayIdx]
                preDelayBuf[preDelayIdx] = signal
                preDelayIdx = (preDelayIdx + 1) % preDelayBuf.size

                var wetL = 0.0
                var wetR = 0.0
                for (i in 0..3) {
                    wetL += processComb(
                        input = delayedInput,
                        buf = combBuffersL[i],
                        idxArr = combIndicesL,
                        filterStore = combFilterStoreL,
                        slot = i
                    )
                    wetR += processComb(
                        input = delayedInput,
                        buf = combBuffersR[i],
                        idxArr = combIndicesR,
                        filterStore = combFilterStoreR,
                        slot = i
                    )
                }

                wetL *= 0.25
                wetR *= 0.25

                for (i in 0..1) {
                    wetL = processAllPass(wetL, allPassBuffersL[i], allPassIndicesL, i)
                    wetR = processAllPass(wetR, allPassBuffersR[i], allPassIndicesR, i)
                }

                val dryMix = 0.72
                val wetMix = 0.42
                val outL = signal * dryMix + wetL * wetMix
                val outR = signal * dryMix + wetR * wetMix
                return Pair(outL, outR)
            }

            return Pair(signal, signal)
        }

        private fun processComb(
            input: Double,
            buf: DoubleArray,
            idxArr: IntArray,
            filterStore: DoubleArray,
            slot: Int
        ): Double {
            val idx = idxArr[slot]
            val output = buf[idx]
            filterStore[slot] = (output * (1.0 - combDamping)) + (filterStore[slot] * combDamping)
            buf[idx] = input + (filterStore[slot] * combFeedback)
            idxArr[slot] = (idx + 1) % buf.size
            return output
        }

        private fun processAllPass(
            input: Double,
            buf: DoubleArray,
            idxArr: IntArray,
            slot: Int
        ): Double {
            val idx = idxArr[slot]
            val bufOut = buf[idx]
            val output = -input + bufOut
            buf[idx] = input + (bufOut * allPassFeedback)
            idxArr[slot] = (idx + 1) % buf.size
            return output
        }
    }
}
