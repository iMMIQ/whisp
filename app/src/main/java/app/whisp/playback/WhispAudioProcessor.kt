// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Low-overhead PCM audio processor for ASMR / voice listening: stereo channel swap, mono downmix,
 * L/R balance attenuation, 80 Hz rumble filter, per-work gain with soft-clip safety, and 3-tier
 * night dynamic softener. Volatile settings take effect on the next frame without resetting
 * playback while [AudioOffload] keeps hardware DSP offload active whenever all effects are neutral.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class WhispAudioProcessor : BaseAudioProcessor() {
    @Volatile var swapChannels: Boolean = false
    @Volatile var monoAudio: Boolean = false
    @Volatile var nightDynamics: Boolean = false
    @Volatile var nightDynamicsStrength: Int = 2
    @Volatile var stereoBalance: Float = 0f
    @Volatile var highPassFilter: Boolean = false
    @Volatile var workGainLinear: Float = 1f

    val hasActiveEffects: Boolean
        get() =
            swapChannels ||
                monoAudio ||
                nightDynamics ||
                highPassFilter ||
                abs(stereoBalance) > 0.005f ||
                abs(workGainLinear - 1f) > 0.005f

    // [0]=envelope, [1]=hpPrevInL, [2]=hpPrevOutL, [3]=hpPrevInR, [4]=hpPrevOutR
    private val dspState = FloatArray(5)
    private var multiHpPrevIn = FloatArray(0)
    private var multiHpPrevOut = FloatArray(0)
    private var multiFrameScratch = FloatArray(0)
    private var attackCoeff: Float = 0.05f
    private var releaseCoeff: Float = 0.002f
    private var hpAlpha: Float = 0.988f
    private var pcm16Scratch = ShortArray(0)
    private var pcmFloatScratch = FloatArray(0)

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        if (
            inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
                inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val sr = inputAudioFormat.sampleRate.coerceAtLeast(8000).toDouble()
        attackCoeff = (1.0 - exp(-1.0 / (0.004 * sr))).toFloat()
        releaseCoeff = (1.0 - exp(-1.0 / (0.180 * sr))).toFloat()
        val rc = 1.0 / (2.0 * PI * 80.0)
        hpAlpha = (rc / (rc + 1.0 / sr)).toFloat()
        val ch = inputAudioFormat.channelCount.coerceAtLeast(1)
        if (multiHpPrevIn.size != ch) {
            multiHpPrevIn = FloatArray(ch)
            multiHpPrevOut = FloatArray(ch)
            multiFrameScratch = FloatArray(ch)
        }
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        dspState.fill(0f)
        multiHpPrevIn.fill(0f)
        multiHpPrevOut.fill(0f)
    }

    override fun onReset() {
        dspState.fill(0f)
        multiHpPrevIn = FloatArray(0)
        multiHpPrevOut = FloatArray(0)
        multiFrameScratch = FloatArray(0)
        pcm16Scratch = ShortArray(0)
        pcmFloatScratch = FloatArray(0)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val swap = swapChannels
        val mono = monoAudio
        val nightStrength = if (nightDynamics) nightDynamicsStrength.coerceIn(1, 3) else 0
        val balance = stereoBalance.coerceIn(-1f, 1f)
        val gain = workGainLinear.coerceIn(0.25f, 4f)
        val hp = if (highPassFilter) hpAlpha else 0f
        val out = replaceOutputBuffer(remaining)
        val hasFloatStage =
            nightStrength > 0 || abs(balance) > 0.005f || abs(gain - 1f) > 0.005f || hp > 0f
        if (!swap && !mono && !hasFloatStage) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        processPcm(
            input = inputBuffer,
            output = out,
            isFloat = encoding == C.ENCODING_PCM_FLOAT,
            channels = inputAudioFormat.channelCount,
            swap = swap,
            mono = mono,
            nightStrength = nightStrength,
            balance = balance,
            gainLinear = gain,
            hpCoeff = hp,
            hasFloatStage = hasFloatStage,
        )
        out.flip()
    }

    private fun processPcm(
        input: ByteBuffer,
        output: ByteBuffer,
        isFloat: Boolean,
        channels: Int,
        swap: Boolean,
        mono: Boolean,
        nightStrength: Int,
        balance: Float,
        gainLinear: Float,
        hpCoeff: Float,
        hasFloatStage: Boolean,
    ) {
        val bytesPerSample = if (isFloat) 4 else 2
        if (channels == 2) {
            val frameBytes = bytesPerSample * 2
            val frames = input.remaining() / frameBytes
            if (frames > 0) {
                val byteLen = frames * frameBytes
                if (DspNative.available && input.isDirect && output.isDirect) {
                    if (isFloat) {
                        DspNative.processPcmFloatStereo(
                            input,
                            input.position(),
                            output,
                            output.position(),
                            frames,
                            swap,
                            mono,
                            nightStrength,
                            balance,
                            gainLinear,
                            hpCoeff,
                            attackCoeff,
                            releaseCoeff,
                            dspState,
                        )
                    } else {
                        DspNative.processPcm16Stereo(
                            input,
                            input.position(),
                            output,
                            output.position(),
                            frames,
                            swap,
                            mono,
                            nightStrength,
                            balance,
                            gainLinear,
                            hpCoeff,
                            attackCoeff,
                            releaseCoeff,
                            dspState,
                        )
                    }
                    input.position(input.position() + byteLen)
                    output.position(output.position() + byteLen)
                } else {
                    processStereoFallback(
                        input,
                        output,
                        isFloat,
                        frames * 2,
                        swap,
                        mono,
                        nightStrength,
                        balance,
                        gainLinear,
                        hpCoeff,
                        hasFloatStage,
                    )
                }
            }
            while (input.hasRemaining()) output.put(input.get())
            return
        }
        val frameBytes = channels * bytesPerSample
        if (multiHpPrevIn.size < channels) {
            multiHpPrevIn = FloatArray(channels)
            multiHpPrevOut = FloatArray(channels)
            multiFrameScratch = FloatArray(channels)
        }
        val hasHp = hpCoeff > 0f
        val hasGain = abs(gainLinear - 1f) > 0.005f
        while (input.remaining() >= frameBytes) {
            val startPos = input.position()
            var peak = 0f
            var sum = 0f
            for (c in 0 until channels) {
                var sample = readSample(input, startPos + c * bytesPerSample, isFloat)
                if (hasHp) {
                    val y = hpCoeff * (multiHpPrevOut[c] + sample - multiHpPrevIn[c])
                    multiHpPrevIn[c] = sample
                    multiHpPrevOut[c] = y
                    sample = y
                }
                if (hasGain) sample *= gainLinear
                multiFrameScratch[c] = sample
                sum += sample
                peak = max(peak, abs(sample))
            }
            val monoVal = if (mono && channels > 1) sum / channels else 0f
            if (mono && channels > 1) {
                peak = abs(monoVal)
            }
            val gain = if (nightStrength > 0) computeNightGain(peak, nightStrength) else 1f
            for (c in 0 until channels) {
                val raw = (if (mono && channels > 1) monoVal else multiFrameScratch[c]) * gain
                val processed = if (hasFloatStage) softClip(raw) else raw
                if (isFloat) output.putFloat(processed)
                else output.putShort(floatToPcm16(processed))
            }
            input.position(startPos + frameBytes)
        }
        while (input.hasRemaining()) output.put(input.get())
    }

    private fun processStereoFallback(
        input: ByteBuffer,
        output: ByteBuffer,
        isFloat: Boolean,
        sampleCount: Int,
        swap: Boolean,
        mono: Boolean,
        nightStrength: Int,
        balance: Float,
        gainLinear: Float,
        hpCoeff: Float,
        hasFloatStage: Boolean,
    ) {
        if (!isFloat && !hasFloatStage) {
            if (pcm16Scratch.size < sampleCount) pcm16Scratch = ShortArray(sampleCount)
            val samples = pcm16Scratch
            input.asShortBuffer().get(samples, 0, sampleCount)
            input.position(input.position() + sampleCount * 2)
            var i = 0
            if (mono) {
                while (i < sampleCount) {
                    val m = ((samples[i].toInt() + samples[i + 1].toInt()) / 2).toShort()
                    samples[i] = m
                    samples[i + 1] = m
                    i += 2
                }
            } else if (swap) {
                while (i < sampleCount) {
                    val tmp = samples[i]
                    samples[i] = samples[i + 1]
                    samples[i + 1] = tmp
                    i += 2
                }
            }
            output.asShortBuffer().put(samples, 0, sampleCount)
            output.position(output.position() + sampleCount * 2)
            return
        }
        if (pcmFloatScratch.size < sampleCount) pcmFloatScratch = FloatArray(sampleCount)
        val floats = pcmFloatScratch
        if (isFloat) {
            input.asFloatBuffer().get(floats, 0, sampleCount)
            input.position(input.position() + sampleCount * 4)
        } else {
            if (pcm16Scratch.size < sampleCount) pcm16Scratch = ShortArray(sampleCount)
            val shorts = pcm16Scratch
            input.asShortBuffer().get(shorts, 0, sampleCount)
            input.position(input.position() + sampleCount * 2)
            for (i in 0 until sampleCount) floats[i] = shorts[i] * INV_PCM16
        }
        val hasBalance = abs(balance) > 0.005f
        val hasGain = abs(gainLinear - 1f) > 0.005f
        val hasHp = hpCoeff > 0f
        val leftMul = (1f - balance).coerceIn(0f, 1f)
        val rightMul = (1f + balance).coerceIn(0f, 1f)
        var prevInL = dspState[1]
        var prevOutL = dspState[2]
        var prevInR = dspState[3]
        var prevOutR = dspState[4]
        var i = 0
        while (i < sampleCount) {
            var l = floats[i]
            var r = floats[i + 1]
            if (mono) {
                val m = (l + r) * 0.5f
                l = m
                r = m
            } else if (swap) {
                val tmp = l
                l = r
                r = tmp
            }
            if (hasHp) {
                val yl = hpCoeff * (prevOutL + l - prevInL)
                val yr = hpCoeff * (prevOutR + r - prevInR)
                prevInL = l
                prevOutL = yl
                prevInR = r
                prevOutR = yr
                l = yl
                r = yr
            }
            if (hasGain) {
                l *= gainLinear
                r *= gainLinear
            }
            if (nightStrength > 0) {
                val g = computeNightGain(max(abs(l), abs(r)), nightStrength)
                l *= g
                r *= g
            }
            if (hasBalance) {
                l *= leftMul
                r *= rightMul
            }
            if (hasFloatStage) {
                l = softClip(l)
                r = softClip(r)
            }
            floats[i] = l
            floats[i + 1] = r
            i += 2
        }
        dspState[1] = prevInL
        dspState[2] = prevOutL
        dspState[3] = prevInR
        dspState[4] = prevOutR
        if (isFloat) {
            output.asFloatBuffer().put(floats, 0, sampleCount)
            output.position(output.position() + sampleCount * 4)
        } else {
            val shorts = pcm16Scratch
            for (k in 0 until sampleCount) shorts[k] = floatToPcm16(floats[k])
            output.asShortBuffer().put(shorts, 0, sampleCount)
            output.position(output.position() + sampleCount * 2)
        }
    }

    private fun readSample(buffer: ByteBuffer, offset: Int, isFloat: Boolean): Float =
        if (isFloat) buffer.getFloat(offset) else buffer.getShort(offset) * INV_PCM16

    internal fun computeNightGain(peak: Float, strength: Int = 2): Float {
        var env = dspState[0]
        env += (if (peak > env) attackCoeff else releaseCoeff) * (peak - env)
        dspState[0] = env
        val makeup: Float
        val threshold: Float
        val ceiling: Float
        when (strength) {
            1 -> {
                makeup = 1.22f
                threshold = 0.22f
                ceiling = 0.85f
            }
            3 -> {
                makeup = 1.65f
                threshold = 0.11f
                ceiling = 0.62f
            }
            else -> {
                makeup = 1.42f
                threshold = 0.16f
                ceiling = 0.75f
            }
        }
        if (env <= threshold) return makeup
        val compressed = threshold * sqrt(sqrt(env / threshold))
        val target = (compressed / env) * makeup
        val ceilingGain = if (env > 0.0001f) ceiling / env else makeup
        return minOf(target, ceilingGain).coerceIn(0.08f, makeup)
    }

    private fun softClip(sample: Float): Float {
        val a = abs(sample)
        if (a <= 0.85f) return sample
        val excess = a - 0.85f
        val shaped = 0.85f + 0.14f * (excess / (excess + 0.14f))
        return if (sample >= 0f) shaped else -shaped
    }

    private fun floatToPcm16(sample: Float): Short =
        (sample.coerceIn(-1f, 1f) * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()

    companion object {
        private const val INV_PCM16 = 1f / 32768f

        fun dbToLinear(db: Float): Float = 10.0.pow(db.coerceIn(-12f, 12f) / 20.0).toFloat()
    }
}
