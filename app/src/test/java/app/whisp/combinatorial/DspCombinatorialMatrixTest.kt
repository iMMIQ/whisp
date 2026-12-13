// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.combinatorial

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import app.whisp.playback.WhispAudioProcessor
import app.whisp.testing.PairwiseGenerator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/**
 * Pure-JVM Pairwise t=2 matrix test across all 6 DSP toggles × encodings (PCM16, Float) × channel
 * layouts (mono, stereo, 5.1 surround) × synthetic signal types, verifying numerical safety,
 * symmetry, DC attenuation, flush isolation, and neutral bit-exact passthrough.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class DspCombinatorialMatrixTest {
    private enum class SignalKind {
        SILENCE,
        WHISPER,
        FULL_SCALE_BURST,
        DC_OFFSET,
        ASYMMETRIC_TONE,
    }

    private fun generateSignal(
        kind: SignalKind,
        frames: Int,
        channels: Int,
        isFloat: Boolean,
    ): ByteBuffer {
        val bytesPerSample = if (isFloat) 4 else 2
        val buf =
            ByteBuffer.allocate(frames * channels * bytesPerSample).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                val sample: Float =
                    when (kind) {
                        SignalKind.SILENCE -> 0f
                        SignalKind.WHISPER -> 0.03f * sin(f * 0.15).toFloat()
                        SignalKind.FULL_SCALE_BURST -> if (f % 2 == 0) 0.98f else -0.98f
                        SignalKind.DC_OFFSET -> 0.35f
                        SignalKind.ASYMMETRIC_TONE ->
                            if (c % 2 == 0) 0.4f * sin(f * 0.12).toFloat()
                            else -0.15f * sin(f * 0.23).toFloat()
                    }
                if (isFloat) {
                    buf.putFloat(sample)
                } else {
                    buf.putShort((sample * 32767f).toInt().coerceIn(-32768, 32767).toShort())
                }
            }
        }
        buf.flip()
        return buf
    }

    private fun readFloats(buf: ByteBuffer, isFloat: Boolean): FloatArray {
        val dup = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val count = dup.remaining() / (if (isFloat) 4 else 2)
        return FloatArray(count) {
            if (isFloat) dup.float else dup.short.toFloat() / 32768f
        }
    }

    @Test
    fun pairwiseDspMatrixMaintainsStabilityBoundsSymmetryAndHighPassAcrossLayouts() {
        val domains: List<List<Any?>> =
            listOf(
                listOf(false, true), // swapChannels
                listOf(false, true), // monoAudio
                listOf(0, 1, 2, 3), // nightStrength (0 = off)
                listOf(-1f, -0.5f, 0f, 0.5f, 1f), // stereoBalance
                listOf(-12f, -6f, 0f, 6f, 12f), // workGainDb
                listOf(false, true), // highPassFilter
                listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT), // encoding
                listOf(1, 2, 6), // channels
                SignalKind.entries, // signalKind
            )
        val matrix = PairwiseGenerator.generate(domains)
        PairwiseGenerator.assertFullPairwiseCoverage(domains, matrix)

        val frames = 400
        for ((idx, row) in matrix.withIndex()) {
            val swap = row[0] as Boolean
            val mono = row[1] as Boolean
            val nightStrength = row[2] as Int
            val balance = row[3] as Float
            val workGainDb = row[4] as Float
            val highPass = row[5] as Boolean
            val encoding = row[6] as Int
            val channels = row[7] as Int
            val signal = row[8] as SignalKind
            val isFloat = encoding == C.ENCODING_PCM_FLOAT

            val processor = WhispAudioProcessor()
            val format = AudioProcessor.AudioFormat(44100, channels, encoding)
            assertEquals(format, processor.configure(format))
            processor.swapChannels = swap
            processor.monoAudio = mono
            processor.nightDynamics = nightStrength > 0
            processor.nightDynamicsStrength = nightStrength.coerceIn(1, 3)
            processor.stereoBalance = balance
            processor.workGainLinear = WhispAudioProcessor.dbToLinear(workGainDb)
            processor.highPassFilter = highPass
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

            val expectedActive =
                swap ||
                    mono ||
                    nightStrength > 0 ||
                    highPass ||
                    abs(balance) > 0.005f ||
                    abs(workGainDb) > 0.05f
            assertEquals(
                "hasActiveEffects mismatch at row #$idx",
                expectedActive,
                processor.hasActiveEffects,
            )

            val input = generateSignal(signal, frames, channels, isFloat)
            val inputCopy = ByteArray(input.remaining()).also { input.duplicate().get(it) }
            processor.queueInput(input)
            val output = processor.output
            assertEquals(
                "Output byte count must equal input at row #$idx",
                inputCopy.size,
                output.remaining(),
            )

            // Invariant 1: Neutral config is strictly bit-exact passthrough.
            if (!expectedActive) {
                val outBytes = ByteArray(output.remaining()).also { output.duplicate().get(it) }
                assertArrayEquals(
                    "Neutral passthrough must be bit-exact at row #$idx",
                    inputCopy,
                    outBytes,
                )
                continue
            }

            val samples = readFloats(output, isFloat)
            // Invariant 2: Never emits NaN, Infinity, or out-of-range samples.
            for (s in samples) {
                assertFalse("NaN output at row #$idx", s.isNaN())
                assertFalse("Infinite output at row #$idx", s.isInfinite())
                assertTrue("Sample $s exceeded [-1.05, 1.05] at row #$idx", abs(s) <= 1.05f)
            }

            // Invariant 3: Silence input remains silent regardless of DSP combination.
            if (signal == SignalKind.SILENCE) {
                assertTrue(
                    "Silence must stay silent at row #$idx",
                    samples.all { abs(it) < 1e-4f },
                )
            }

            // Invariant 4: Mono downmix equalizes channels when stereo balance is centered.
            if (mono && channels > 1 && abs(balance) < 0.005f) {
                for (f in 0 until frames) {
                    val base = samples[f * channels]
                    for (c in 1 until channels) {
                        assertEquals(
                            "Mono channels diverged at row #$idx frame=$f ch=$c",
                            base,
                            samples[f * channels + c],
                            1e-3f,
                        )
                    }
                }
            }

            // Invariant 5: Extreme stereo balance (-1 or +1) silences the opposite stereo channel.
            if (channels == 2 && abs(balance) >= 0.99f) {
                val mutedChannel = if (balance < 0f) 1 else 0
                for (f in 0 until frames) {
                    assertEquals(
                        "Muted balance channel not zero at row #$idx",
                        0f,
                        samples[f * 2 + mutedChannel],
                        1e-3f,
                    )
                }
            }

            // Invariant 6: High-pass filter decays pure DC offset on ANY channel layout when not
            // heavily boosted by +12dB makeup.
            if (
                highPass && signal == SignalKind.DC_OFFSET && workGainDb <= 0f && nightStrength == 0
            ) {
                val tailPeak = samples.takeLast(channels * 10).maxOf { abs(it) }
                assertTrue(
                    "High-pass DC tail should decay below 0.08 on ${channels}ch (got $tailPeak) at row #$idx",
                    tailPeak < 0.08f,
                )
            }
        }
    }

    @Test
    fun flushResetsHighPassAndEnvelopeStateBetweenTracks() {
        val processor = WhispAudioProcessor()
        val format = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_FLOAT)
        processor.configure(format)
        processor.nightDynamics = true
        processor.nightDynamicsStrength = 3
        processor.highPassFilter = true
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        // Feed loud burst so envelope & high-pass state saturate.
        processor.queueInput(generateSignal(SignalKind.FULL_SCALE_BURST, 300, 2, isFloat = true))
        processor.output

        // Flush and feed identical reference whisper twice from freshly flushed states -> exact
        // match!
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.queueInput(generateSignal(SignalKind.WHISPER, 64, 2, isFloat = true))
        val firstRun = readFloats(processor.output, isFloat = true)

        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.queueInput(generateSignal(SignalKind.WHISPER, 64, 2, isFloat = true))
        val secondRun = readFloats(processor.output, isFloat = true)

        assertArrayEquals(firstRun, secondRun, 1e-6f)
    }
}
