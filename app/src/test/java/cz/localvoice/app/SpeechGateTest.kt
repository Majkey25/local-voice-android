package cz.localvoice.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class SpeechGateTest {
    private val gate = SpeechGate()

    @Test
    fun rejectsSilence() {
        assertFailsWith<IllegalArgumentException> {
            gate.trim(FloatArray(16_000), 16_000)
        }
    }

    @Test
    fun rejectsSeparatedNoiseBursts() {
        val samples = FloatArray(16_000)
        repeat(8) { burst ->
            val start = burst * 640
            for (index in start until start + 320) samples[index] = 0.1f
        }

        assertFailsWith<IllegalArgumentException> {
            gate.trim(samples, 16_000)
        }
    }

    @Test
    fun partialLastFrameCountsOnlyItsRecordedSamples() {
        // 100 ms of silence followed by 156 ms of activity in a 4096-sample read.
        val short = FloatArray(4_096) { if (it < 1_600) 0f else 0.1f }
        assertFailsWith<IllegalArgumentException> { gate.trim(short, 16_000) }

        val exact = short + FloatArray(64) { 0.1f }
        assertEquals(exact.size, gate.trim(exact, 16_000).size)
    }

    @Test
    fun acceptsPartialFramesThatReachTheConfiguredMinimum() {
        val custom = SpeechGate(minimumSpeechMs = 145, paddingMs = 0)
        val samples = FloatArray(1_160) { 0.1f }
        assertFailsWith<IllegalArgumentException> { custom.trim(samples.copyOf(1_159), 8_000) }
        assertEquals(samples.size, custom.trim(samples, 8_000).size)
    }

    @Test
    fun keepsTheOriginalBufferWhenPaddingCoversTheRecording() {
        val samples = FloatArray(16_000) { if (it in 1_600 until 14_400) 0.1f else 0f }
        assertSame(samples, gate.trim(samples, 16_000))
        samples[samples.lastIndex] = Float.POSITIVE_INFINITY
        assertFailsWith<IllegalArgumentException> { gate.trim(samples, 16_000) }
    }

    @Test
    fun trimsSilenceAroundContiguousSpeech() {
        val samples = FloatArray(32_000)
        for (index in 8_000 until 24_000) {
            samples[index] = if (index % 2 == 0) 0.1f else -0.1f
        }

        assertEquals(19_840, gate.trim(samples, 16_000).size)
    }

    @Test
    fun rejectsInvalidSamples() {
        assertFailsWith<IllegalArgumentException> { gate.trim(FloatArray(1), 0) }
        assertFailsWith<IllegalArgumentException> { gate.trim(floatArrayOf(Float.NaN), 16_000) }
    }
}
