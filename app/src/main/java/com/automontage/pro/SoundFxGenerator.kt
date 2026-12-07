package com.automontage.pro

import android.content.Context
import android.media.MediaPlayer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

object SoundFxGenerator {

    private const val SAMPLE_RATE = 44100

    fun generateSfxPcm(type: Int): ShortArray {
        return when (type) {
            0 -> generateWhooshPcm()
            1 -> generateBassImpactPcm()
            2 -> generateGlitchZapPcm()
            3 -> generatePopChimePcm()
            10 -> generateThunderHookPcm()
            else -> ShortArray(0)
        }
    }

    fun getHookSfxType(hookType: HookType): Int {
        return when (hookType) {
            HookType.THUNDER -> 10
            HookType.CLOUD -> 0
            HookType.FIRE_SHOCKWAVE -> 1
            HookType.CYBER_GLITCH -> 2
            HookType.CINEMA_SCOPE -> 0
            HookType.NEON_HUD -> 3
        }
    }

    fun previewSfx(context: Context, sfxIndex: Int) {
        if (sfxIndex == 4) return
        val pcm = generateSfxPcm(sfxIndex)
        if (pcm.isEmpty()) return
        playPcmAsWav(context, pcm, "preview_sfx_$sfxIndex.wav")
    }

    fun previewVocalDspDemo(
        context: Context,
        noiseReductionEnabled: Boolean,
        cathedralReverbEnabled: Boolean
    ) {
        val durationSec = 2.6
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val raw = ShortArray(totalSamples)
        val rng = Random(101)
        var phase = 0.0

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val pitch = when {
                t < 0.55 -> 196.0
                t < 1.15 -> 220.0
                t < 1.65 -> 246.94
                else -> 0.0
            }
            val voiceEnv = if (pitch > 0.0) {
                val localT = (t % 0.55) / 0.55
                sin(PI * localT.coerceIn(0.0, 1.0))
            } else {
                0.0
            }
            if (pitch > 0.0) {
                phase += 2.0 * PI * pitch / SAMPLE_RATE
            }
            val harmonicVoice = if (pitch > 0.0) {
                (sin(phase) * 0.65 + sin(phase * 2.0) * 0.25 + sin(phase * 3.0) * 0.10) * voiceEnv * 15000.0
            } else {
                0.0
            }
            val backgroundNoise = rng.nextDouble(-1200.0, 1200.0)
            raw[i] = (harmonicVoice + backgroundNoise).toInt().coerceIn(-32767, 32767).toShort()
        }

        val processed = SfxMixerAudioProcessor.processSingleBlockForPreview(
            inputMono = raw,
            sampleRate = SAMPLE_RATE,
            noiseReductionEnabled = noiseReductionEnabled,
            cathedralReverbEnabled = cathedralReverbEnabled
        )
        playPcmAsWav(context, processed, "preview_vocal_dsp.wav")
    }

    private fun playPcmAsWav(context: Context, pcm: ShortArray, fileName: String) {
        val wavFile = File(context.cacheDir, fileName)
        writeWavFile(wavFile, pcm, SAMPLE_RATE)
        try {
            val mp = MediaPlayer()
            mp.setDataSource(wavFile.absolutePath)
            mp.prepare()
            mp.setOnCompletionListener { it.release() }
            mp.start()
        } catch (_: Exception) {
        }
    }

    private fun generateWhooshPcm(): ShortArray {
        val durationSec = 0.42
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val out = ShortArray(totalSamples)
        var filtered = 0.0
        val rng = Random(42)
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / totalSamples
            val env = sin(PI * t) * sin(PI * t)
            val cutoff = 0.04 + 0.28 * sin(PI * t)
            val white = rng.nextDouble(-1.0, 1.0)
            filtered += cutoff * (white - filtered)
            val sample = (filtered * env * 26000.0).toInt().coerceIn(-32767, 32767)
            out[i] = sample.toShort()
        }
        return out
    }

    private fun generateBassImpactPcm(): ShortArray {
        val durationSec = 0.55
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val out = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val freq = 135.0 * exp(-t * 6.5) + 36.0
            phase += 2.0 * PI * freq / SAMPLE_RATE
            val env = exp(-t * 5.2)
            val wave = sin(phase) * 0.85 + sin(phase * 2.0) * 0.15
            out[i] = (wave * env * 29000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun generateGlitchZapPcm(): ShortArray {
        val durationSec = 0.30
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val out = ShortArray(totalSamples)
        val rng = Random(99)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val modFreq = if ((i / 600) % 2 == 0) 920.0 else 380.0
            phase += 2.0 * PI * modFreq / SAMPLE_RATE
            val env = exp(-t * 8.0)
            val sq = if (sin(phase) >= 0) 0.7 else -0.7
            val noise = rng.nextDouble(-0.3, 0.3)
            out[i] = ((sq + noise) * env * 22000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun generatePopChimePcm(): ShortArray {
        val durationSec = 0.22
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val out = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val freq = 420.0 + 520.0 * exp(-t * 25.0)
            phase += 2.0 * PI * freq / SAMPLE_RATE
            val env = exp(-t * 14.0)
            out[i] = (sin(phase) * env * 24000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun generateThunderHookPcm(): ShortArray {
        val durationSec = 1.15
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val out = ShortArray(totalSamples)
        val rng = Random(777)
        var lowPass = 0.0
        var subPhase = 0.0
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val crackEnv = if (t < 0.14) exp(-t * 12.0) else 0.0
            val rumbleEnv = exp(-t * 2.4)
            val noise = rng.nextDouble(-1.0, 1.0)
            lowPass += 0.035 * (noise - lowPass)
            subPhase += 2.0 * PI * 48.0 / SAMPLE_RATE
            val signal = (noise * crackEnv * 0.75) + (lowPass * rumbleEnv * 1.4) + (sin(subPhase) * rumbleEnv * 0.5)
            out[i] = (signal * 27000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun writeWavFile(file: File, pcm: ShortArray, sampleRate: Int) {
        val dataSize = pcm.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray())
        header.putInt(dataSize)

        FileOutputStream(file).use { fos ->
            fos.write(header.array())
            val dataBuf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm) dataBuf.putShort(s)
            fos.write(dataBuf.array())
        }
    }
}
