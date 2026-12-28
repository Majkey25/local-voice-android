package cz.localvoice.app

import kotlin.math.sqrt

// Both the speech gate and the recognizer treat the original recording as read-only.
internal fun FloatArray.audioWindow(start: Int, endExclusive: Int): FloatArray =
    if (start == 0 && endExclusive == size) this else copyOfRange(start, endExclusive)

class SpeechGate(
    private val minimumRms: Double = 0.005,
    private val minimumSpeechMs: Int = 160,
    private val paddingMs: Int = 120,
) {
    init {
        require(minimumRms > 0 && minimumSpeechMs > 0 && paddingMs >= 0) {
            "Invalid speech gate configuration"
        }
    }

    fun trim(samples: FloatArray, sampleRate: Int): FloatArray {
        require(sampleRate > 0 && samples.isNotEmpty()) { "Invalid audio" }
        val frameSize = (sampleRate * FRAME_MS / 1_000).coerceAtLeast(1)
        val requiredSamples = (sampleRate.toLong() * minimumSpeechMs + 999) / 1_000
        var runStart = -1
        var speechStart = -1
        var lastActiveEnd = -1
        for (start in samples.indices step frameSize) {
            val end = minOf(start + frameSize, samples.size)
            var energy = 0.0
            for (index in start until end) {
                val sample = samples[index]
                require(sample.isFinite()) { "Invalid audio samples" }
                energy += sample * sample
            }
            if (sqrt(energy / (end - start)) >= minimumRms) {
                if (runStart < 0) runStart = start
                if (speechStart < 0 && end - runStart >= requiredSamples) speechStart = runStart
                if (speechStart >= 0) lastActiveEnd = end
            } else {
                runStart = -1
            }
        }
        require(speechStart >= 0) { "No speech detected" }
        val padding = sampleRate * paddingMs / 1_000
        return samples.audioWindow(
            (speechStart - padding).coerceAtLeast(0),
            (lastActiveEnd + padding).coerceAtMost(samples.size),
        )
    }

    private companion object {
        const val FRAME_MS = 20
    }
}
