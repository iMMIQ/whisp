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
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class AudioDspTelemetry(
    val leftLevel: Float = 0f,
    val rightLevel: Float = 0f,
    val gainReductionDb: Float = 0f,
    val active: Boolean = false,
)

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
    @Volatile var telemetryEnabled: Boolean = false

    @Volatile private var meterLeft: Float = 0f
    @Volatile private var meterRight: Float = 0f
    @Volatile private var meterGainReductionDb: Float = 0f
    @Volatile private var meterActive: Boolean = false

    fun currentTelemetry(): AudioDspTelemetry =
        AudioDspTelemetry(
            leftLevel = meterLeft,
            rightLevel = meterRight,
            gainReductionDb = meterGainReductionDb,
            active = meterActive && hasActiveEffects,
        )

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
    private var prevNightActive = false
    private var prevNightStrength = 0
    private var prevHpActive = false
    private var hasProcessedFrames = false
    private var smoothedGainLinear = 1f
    private var smoothedBalance = 0f

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        if (
            (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
                inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) ||
                inputAudioFormat.channelCount <= 0 ||
                inputAudioFormat.sampleRate <= 0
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
        prevNightActive = false
        prevNightStrength = 0
        prevHpActive = false
        hasProcessedFrames = false
        smoothedGainLinear = workGainLinear.coerceIn(0.25f, 4f)
        smoothedBalance = stereoBalance.coerceIn(-1f, 1f)
        meterLeft = 0f
        meterRight = 0f
        meterGainReductionDb = 0f
        meterActive = false
    }

    override fun onReset() {
        dspState.fill(0f)
        multiHpPrevIn = FloatArray(0)
        multiHpPrevOut = FloatArray(0)
        multiFrameScratch = FloatArray(0)
        pcm16Scratch = ShortArray(0)
        pcmFloatScratch = FloatArray(0)
        prevNightActive = false
        prevNightStrength = 0
        prevHpActive = false
        hasProcessedFrames = false
        smoothedGainLinear = 1f
        smoothedBalance = 0f
        meterLeft = 0f
        meterRight = 0f
        meterGainReductionDb = 0f
        meterActive = false
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val channels = inputAudioFormat.channelCount
        val swap = swapChannels && channels >= 2
        val mono = monoAudio && channels >= 2
        val nightStrength = if (nightDynamics) nightDynamicsStrength.coerceIn(1, 3) else 0
        val balance = if (channels >= 2) stereoBalance.coerceIn(-1f, 1f) else 0f
        val gain = workGainLinear.coerceIn(0.25f, 4f)
        val hp = if (highPassFilter) hpAlpha else 0f
        // Clear stale filter / envelope history when an effect is toggled off or re-enabled, and
        // smoothly ramp across the night-dynamics makeup step to avoid mid-playback clicks.
        val nightActive = nightStrength > 0
        fun makeupFor(strength: Int): Float =
            when (strength) {
                1 -> 1.22f
                3 -> 1.65f
                else -> 1.42f
            }
        if (hasProcessedFrames && nightActive != prevNightActive) {
            val transitionStrength = if (nightActive) nightStrength else prevNightStrength
            val makeup = makeupFor(transitionStrength)
            smoothedGainLinear =
                (if (nightActive) smoothedGainLinear / makeup else smoothedGainLinear * makeup)
                    .coerceIn(0.25f, 4f)
        } else if (
            hasProcessedFrames &&
                nightActive &&
                prevNightActive &&
                nightStrength != prevNightStrength
        ) {
            val ratio = makeupFor(prevNightStrength) / makeupFor(nightStrength)
            smoothedGainLinear = (smoothedGainLinear * ratio).coerceIn(0.25f, 4f)
        }
        if (!nightActive || !prevNightActive) dspState[0] = 0f
        prevNightActive = nightActive
        prevNightStrength = nightStrength
        val hpActive = hp > 0f
        if (!hpActive || !prevHpActive) {
            dspState[1] = 0f
            dspState[2] = 0f
            dspState[3] = 0f
            dspState[4] = 0f
            multiHpPrevIn.fill(0f)
            multiHpPrevOut.fill(0f)
        }
        prevHpActive = hpActive

        val encoding = inputAudioFormat.encoding
        val isFloat = encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val totalFrames = remaining / (channels * bytesPerSample)
        val rampActive =
            hasProcessedFrames &&
                totalFrames > 0 &&
                (abs(gain - smoothedGainLinear) > 0.005f || abs(balance - smoothedBalance) > 0.005f)
        val startGain = if (rampActive) smoothedGainLinear else gain
        val startBalance = if (rampActive) smoothedBalance else balance
        val endGain =
            if (rampActive && totalFrames < RAMP_FRAMES) {
                startGain + (gain - startGain) * (totalFrames.toFloat() / RAMP_FRAMES)
            } else gain
        val endBalance =
            if (rampActive && totalFrames < RAMP_FRAMES) {
                startBalance + (balance - startBalance) * (totalFrames.toFloat() / RAMP_FRAMES)
            } else balance
        if (totalFrames > 0) {
            smoothedGainLinear = endGain
            smoothedBalance = endBalance
            hasProcessedFrames = true
        }

        val out = replaceOutputBuffer(remaining)
        val hasFloatStage =
            nightStrength > 0 ||
                abs(endBalance) > 0.005f ||
                abs(endGain - 1f) > 0.005f ||
                hp > 0f ||
                rampActive
        if (!swap && !mono && !hasFloatStage) {
            out.put(inputBuffer)
            out.flip()
            meterActive = false
            meterLeft = 0f
            meterRight = 0f
            meterGainReductionDb = 0f
            return
        }
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            out.put(inputBuffer)
            out.flip()
            meterActive = false
            return
        }
        processPcm(
            input = inputBuffer,
            output = out,
            isFloat = isFloat,
            channels = channels,
            swap = swap,
            mono = mono,
            nightStrength = nightStrength,
            balance = endBalance,
            startBalance = startBalance,
            gainLinear = endGain,
            startGainLinear = startGain,
            rampActive = rampActive,
            hpCoeff = hp,
            hasFloatStage = hasFloatStage,
        )
        out.flip()
        if (telemetryEnabled) {
            sampleTelemetry(out, isFloat, channels, nightStrength)
        } else {
            meterActive = false
        }
    }

    private fun sampleTelemetry(
        output: ByteBuffer,
        isFloat: Boolean,
        channels: Int,
        nightStrength: Int,
    ) {
        val bytesPerSample = if (isFloat) 4 else 2
        val frameBytes = channels * bytesPerSample
        val frames = output.remaining() / frameBytes
        if (frames <= 0) return
        val basePos = output.position()
        val stride = (frames / 24).coerceAtLeast(1)
        var peakL = 0f
        var peakR = 0f
        var f = 0
        while (f < frames) {
            val offset = basePos + f * frameBytes
            val l = abs(readSample(output, offset, isFloat))
            val r =
                if (channels >= 2) abs(readSample(output, offset + bytesPerSample, isFloat)) else l
            if (l > peakL) peakL = l
            if (r > peakR) peakR = r
            f += stride
        }
        // Smooth ballistics for pleasing UI meters.
        meterLeft = (meterLeft * 0.45f + peakL.coerceIn(0f, 1f) * 0.55f).coerceIn(0f, 1f)
        meterRight = (meterRight * 0.45f + peakR.coerceIn(0f, 1f) * 0.55f).coerceIn(0f, 1f)
        meterGainReductionDb =
            if (nightStrength > 0) {
                val env = sanitizeFloat(dspState[0])
                val threshold =
                    when (nightStrength) {
                        1 -> 0.22f
                        3 -> 0.11f
                        else -> 0.16f
                    }
                if (env > threshold && env > 0.0001f) {
                    val compressed = threshold * sqrt(sqrt(env / threshold))
                    val ratio = (compressed / env).coerceIn(0.05f, 1f)
                    (-20.0 * log10(ratio.toDouble())).toFloat().coerceIn(0f, 18f)
                } else 0f
            } else 0f
        meterActive = true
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
        startBalance: Float,
        gainLinear: Float,
        startGainLinear: Float,
        rampActive: Boolean,
        hpCoeff: Float,
        hasFloatStage: Boolean,
    ) {
        val bytesPerSample = if (isFloat) 4 else 2
        if (channels == 2) {
            val frameBytes = bytesPerSample * 2
            val frames = input.remaining() / frameBytes
            if (frames > 0) {
                val byteLen = frames * frameBytes
                val handledNative =
                    !rampActive &&
                        DspNative.available &&
                        input.isDirect &&
                        output.isDirect &&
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
                if (handledNative) {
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
                        startBalance,
                        gainLinear,
                        startGainLinear,
                        rampActive,
                        hpCoeff,
                        hasFloatStage,
                    )
                }
            }
            while (input.hasRemaining()) output.put(input.get())
            return
        }
        if (channels == 1) {
            val frames = input.remaining() / bytesPerSample
            if (
                frames > 0 &&
                    !rampActive &&
                    DspNative.available &&
                    input.isDirect &&
                    output.isDirect
            ) {
                val byteLen = frames * bytesPerSample
                val handledNative =
                    if (isFloat) {
                        DspNative.processPcmFloatMono(
                            input,
                            input.position(),
                            output,
                            output.position(),
                            frames,
                            nightStrength,
                            gainLinear,
                            hpCoeff,
                            attackCoeff,
                            releaseCoeff,
                            dspState,
                        )
                    } else {
                        DspNative.processPcm16Mono(
                            input,
                            input.position(),
                            output,
                            output.position(),
                            frames,
                            nightStrength,
                            gainLinear,
                            hpCoeff,
                            attackCoeff,
                            releaseCoeff,
                            dspState,
                        )
                    }
                if (handledNative) {
                    input.position(input.position() + byteLen)
                    output.position(output.position() + byteLen)
                    while (input.hasRemaining()) output.put(input.get())
                    return
                }
            }
        }
        val frameBytes = channels * bytesPerSample
        if (multiHpPrevIn.size < channels) {
            multiHpPrevIn = FloatArray(channels)
            multiHpPrevOut = FloatArray(channels)
            multiFrameScratch = FloatArray(channels)
        }
        val hasHp = hpCoeff > 0f
        if (channels == 1 && hasHp) {
            multiHpPrevIn[0] = dspState[1]
            multiHpPrevOut[0] = dspState[2]
        }
        val totalFrames = input.remaining() / frameBytes
        val rampFrames = if (rampActive) minOf(totalFrames, RAMP_FRAMES) else 0
        var frameIdx = 0
        while (input.remaining() >= frameBytes) {
            val t =
                if (rampFrames > 0 && frameIdx < rampFrames) (frameIdx + 1).toFloat() / rampFrames
                else 1f
            val curGain = startGainLinear + (gainLinear - startGainLinear) * t
            val curBalance = startBalance + (balance - startBalance) * t
            val hasGain = abs(curGain - 1f) > 0.005f
            val hasBalance = channels >= 2 && abs(curBalance) > 0.005f
            val leftMul = (1f - curBalance).coerceIn(0f, 1f)
            val rightMul = (1f + curBalance).coerceIn(0f, 1f)
            val startPos = input.position()
            for (c in 0 until channels) {
                multiFrameScratch[c] = readSample(input, startPos + c * bytesPerSample, isFloat)
            }
            if (!mono && swap && channels >= 2) {
                val tmp = multiFrameScratch[0]
                multiFrameScratch[0] = multiFrameScratch[1]
                multiFrameScratch[1] = tmp
            }
            if (mono && channels > 1) {
                var avg = 0f
                val invChannels = 1f / channels
                for (c in 0 until channels) avg += multiFrameScratch[c] * invChannels
                avg = sanitizeFloat(avg)
                for (c in 0 until channels) multiFrameScratch[c] = avg
            }
            var peak = 0f
            for (c in 0 until channels) {
                var sample = multiFrameScratch[c]
                if (hasHp) {
                    val y = flushDenormal(hpCoeff * (multiHpPrevOut[c] + sample - multiHpPrevIn[c]))
                    multiHpPrevIn[c] = sample
                    multiHpPrevOut[c] = y
                    sample = y
                }
                if (hasGain) sample *= curGain
                multiFrameScratch[c] = sample
                peak = max(peak, abs(sample))
            }
            val gain = if (nightStrength > 0) computeNightGain(peak, nightStrength) else 1f
            for (c in 0 until channels) {
                var raw = multiFrameScratch[c] * gain
                if (hasBalance) {
                    if (c == 0) raw *= leftMul else if (c == 1) raw *= rightMul
                }
                val processed = if (hasFloatStage) softClip(raw) else sanitizeFloat(raw)
                if (isFloat) output.putFloat(processed)
                else output.putShort(floatToPcm16(processed))
            }
            input.position(startPos + frameBytes)
            frameIdx++
        }
        if (channels == 1 && hasHp) {
            dspState[1] = multiHpPrevIn[0]
            dspState[2] = multiHpPrevOut[0]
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
        startBalance: Float,
        gainLinear: Float,
        startGainLinear: Float,
        rampActive: Boolean,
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
                    val m = Math.floorDiv(samples[i].toInt() + samples[i + 1].toInt(), 2).toShort()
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
        val hasHp = hpCoeff > 0f
        val totalFrames = sampleCount / 2
        val rampFrames = if (rampActive) minOf(totalFrames, RAMP_FRAMES) else 0
        var prevInL = sanitizeFloat(dspState[1])
        var prevOutL = sanitizeFloat(dspState[2])
        var prevInR = sanitizeFloat(dspState[3])
        var prevOutR = sanitizeFloat(dspState[4])
        var i = 0
        var frameIdx = 0
        while (i < sampleCount) {
            val t =
                if (rampFrames > 0 && frameIdx < rampFrames) (frameIdx + 1).toFloat() / rampFrames
                else 1f
            val curGain = startGainLinear + (gainLinear - startGainLinear) * t
            val curBalance = startBalance + (balance - startBalance) * t
            val hasGain = abs(curGain - 1f) > 0.005f
            val hasBalance = abs(curBalance) > 0.005f
            val leftMul = (1f - curBalance).coerceIn(0f, 1f)
            val rightMul = (1f + curBalance).coerceIn(0f, 1f)
            var l = sanitizeFloat(floats[i])
            var r = sanitizeFloat(floats[i + 1])
            if (mono) {
                val m = sanitizeFloat(l * 0.5f + r * 0.5f)
                l = m
                r = m
            } else if (swap) {
                val tmp = l
                l = r
                r = tmp
            }
            if (hasHp) {
                val yl = flushDenormal(hpCoeff * (prevOutL + l - prevInL))
                val yr = flushDenormal(hpCoeff * (prevOutR + r - prevInR))
                prevInL = l
                prevOutL = yl
                prevInR = r
                prevOutR = yr
                l = yl
                r = yr
            }
            if (hasGain) {
                l *= curGain
                r *= curGain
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
            frameIdx++
        }
        dspState[1] = flushDenormal(prevInL)
        dspState[2] = flushDenormal(prevOutL)
        dspState[3] = flushDenormal(prevInR)
        dspState[4] = flushDenormal(prevOutR)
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
        if (isFloat) sanitizeFloat(buffer.getFloat(offset)) else buffer.getShort(offset) * INV_PCM16

    internal fun computeNightGain(peak: Float, strength: Int = 2): Float {
        var env = sanitizeFloat(dspState[0])
        val cleanPeak = sanitizeFloat(peak)
        env += (if (cleanPeak > env) attackCoeff else releaseCoeff) * (cleanPeak - env)
        env = flushDenormal(env)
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

    private fun sanitizeFloat(sample: Float): Float = if (sample.isFinite()) sample else 0f

    private fun flushDenormal(value: Float): Float =
        if (!value.isFinite() || abs(value) < 1e-20f) 0f else value

    private fun softClip(sample: Float): Float {
        val clean = sanitizeFloat(sample)
        val a = abs(clean)
        if (a <= 0.85f) return clean
        val excess = a - 0.85f
        val shaped = 0.85f + 0.14f * (excess / (excess + 0.14f))
        return if (clean >= 0f) shaped else -shaped
    }

    private fun floatToPcm16(sample: Float): Short =
        (sanitizeFloat(sample).coerceIn(-1f, 1f) * 32768f)
            .roundToInt()
            .coerceIn(-32768, 32767)
            .toShort()

    companion object {
        private const val INV_PCM16 = 1f / 32768f
        private const val RAMP_FRAMES = 256

        fun dbToLinear(db: Float): Float = 10.0.pow(db.coerceIn(-12f, 12f) / 20.0).toFloat()
    }
}
