// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class WhispAudioProcessorTest {
    private fun pcm16Buffer(vararg samples: Short): ByteBuffer =
        ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach(::putShort)
            flip()
        }

    @Test
    fun swapsChannelsDownmixesMonoAndSoftensLoudPeaks() {
        val processor = WhispAudioProcessor()
        val format = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, processor.configure(format))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        processor.queueInput(pcm16Buffer(1000, -2000, 3000, -4000))
        val pass = processor.output
        assertEquals(1000.toShort(), pass.short)
        assertEquals((-2000).toShort(), pass.short)
        assertEquals(3000.toShort(), pass.short)
        assertEquals((-4000).toShort(), pass.short)

        processor.swapChannels = true
        processor.queueInput(pcm16Buffer(1200, -3400))
        val swapped = processor.output
        assertEquals((-3400).toShort(), swapped.short)
        assertEquals(1200.toShort(), swapped.short)

        processor.swapChannels = false
        processor.monoAudio = true
        processor.queueInput(pcm16Buffer(2000, -600))
        val mono = processor.output
        val mL = mono.short
        val mR = mono.short
        assertEquals(mL, mR)
        assertTrue("Expected mono average ~700, got $mL", abs(mL - 700) <= 2)

        processor.monoAudio = false
        processor.nightDynamics = true
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.queueInput(pcm16Buffer(1000, 1000))
        val whisperOut = processor.output.short.toInt()
        assertTrue("Whisper should be gently boosted (>1200), got $whisperOut", whisperOut > 1200)

        val loudSamples = ShortArray(200) { 32000 }
        processor.queueInput(pcm16Buffer(*loudSamples))
        val loudOut = processor.output
        var lastSample = 0
        while (loudOut.remaining() >= 2) {
            lastSample = abs(loudOut.short.toInt())
        }
        assertTrue("Loud peaks should be restrained (<29000), got $lastSample", lastSample < 29000)
    }

    @Test
    fun appliesBalanceWorkGainHighPassAndNightTiers() {
        val processor = WhispAudioProcessor()
        val format = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, processor.configure(format))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        processor.stereoBalance = -0.5f
        processor.workGainLinear = WhispAudioProcessor.dbToLinear(6.02f)
        processor.queueInput(pcm16Buffer(4000, 4000))
        val balOut = processor.output
        val left = balOut.short.toInt()
        val right = balOut.short.toInt()
        assertTrue("Left should be ~8000, got $left", abs(left - 8000) < 100)
        assertTrue("Right should be ~4000, got $right", abs(right - 4000) < 100)

        processor.stereoBalance = 0f
        processor.workGainLinear = 1f
        processor.highPassFilter = true
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val dc = ShortArray(1000) { 10000 }
        processor.queueInput(pcm16Buffer(*dc))
        val hpOut = processor.output
        var tail = 0
        while (hpOut.remaining() >= 2) tail = abs(hpOut.short.toInt())
        assertTrue("DC should decay below 600, got $tail", tail < 600)

        processor.highPassFilter = false
        processor.nightDynamics = true
        processor.nightDynamicsStrength = 2
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val burst = ShortArray(400) { 32000 }
        processor.queueInput(pcm16Buffer(*burst))
        var stdTail = 0
        val outStd = processor.output
        while (outStd.remaining() >= 2) stdTail = abs(outStd.short.toInt())

        processor.nightDynamicsStrength = 3
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.queueInput(pcm16Buffer(*burst))
        var strongTail = 0
        val outStrong = processor.output
        while (outStrong.remaining() >= 2) strongTail = abs(outStrong.short.toInt())

        assertTrue(
            "Strong tier ($strongTail) should be quieter than standard ($stdTail)",
            strongTail < stdTail,
        )
    }

    @Test
    fun sanitizesNonFiniteFloatsAndSupportsMultichannelSwap() {
        val processor = WhispAudioProcessor()
        val floatStereo = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(floatStereo, processor.configure(floatStereo))
        processor.nightDynamics = true
        processor.highPassFilter = true
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val bad =
            ByteBuffer.allocateDirect(4 * 2 * 4).order(ByteOrder.nativeOrder()).apply {
                putFloat(Float.NaN)
                putFloat(Float.POSITIVE_INFINITY)
                putFloat(Float.NEGATIVE_INFINITY)
                putFloat(0.25f)
                putFloat(0.1f)
                putFloat(-0.1f)
                putFloat(0.05f)
                putFloat(-0.05f)
                flip()
            }
        processor.queueInput(bad)
        val out = processor.output
        while (out.remaining() >= 4) {
            val s = out.float
            assertTrue("Expected finite DSP sample, got $s", s.isFinite())
        }

        val quad = AudioProcessor.AudioFormat(44100, 4, C.ENCODING_PCM_16BIT)
        assertEquals(quad, processor.configure(quad))
        processor.nightDynamics = false
        processor.highPassFilter = false
        processor.swapChannels = true
        processor.stereoBalance = 0f
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val quadIn =
            ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).apply {
                putShort(1000)
                putShort(2000)
                putShort(3000)
                putShort(4000)
                flip()
            }
        processor.queueInput(quadIn)
        val quadOut = processor.output
        assertEquals(2000, quadOut.short.toInt())
        assertEquals(1000, quadOut.short.toInt())
        assertEquals(3000, quadOut.short.toInt())
        assertEquals(4000, quadOut.short.toInt())
    }

    @Test
    fun handlesExtremeFloatMonoAndTierSwitchWithoutPoisoning() {
        val processor = WhispAudioProcessor()
        processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.monoAudio = true
        processor.highPassFilter = true
        processor.nightDynamics = true
        processor.nightDynamicsStrength = 1

        val input =
            ByteBuffer.allocateDirect(8 * 8).order(ByteOrder.nativeOrder()).apply {
                putFloat(Float.MAX_VALUE)
                putFloat(Float.MAX_VALUE)
                putFloat(-Float.MAX_VALUE)
                putFloat(-Float.MAX_VALUE)
                repeat(6) {
                    putFloat(0.2f)
                    putFloat(-0.2f)
                }
                flip()
            }
        processor.queueInput(input)
        val out = processor.output
        while (out.hasRemaining()) {
            assertTrue(out.float.isFinite())
        }

        processor.nightDynamicsStrength = 3
        val input2 =
            ByteBuffer.allocateDirect(8 * 8).order(ByteOrder.nativeOrder()).apply {
                repeat(8) {
                    putFloat(0.15f)
                    putFloat(0.15f)
                }
                flip()
            }
        processor.queueInput(input2)
        val out2 = processor.output
        while (out2.hasRemaining()) {
            assertTrue(out2.float.isFinite())
        }
    }

    @Test
    fun rejectsZeroChannelOrSampleRate() {
        val dsp = WhispAudioProcessor()
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            dsp.configure(AudioProcessor.AudioFormat(44_100, 0, C.ENCODING_PCM_16BIT)),
        )
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            dsp.configure(AudioProcessor.AudioFormat(0, 2, C.ENCODING_PCM_16BIT)),
        )
    }
}
