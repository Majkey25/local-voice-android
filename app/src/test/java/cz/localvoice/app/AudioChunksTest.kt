package cz.localvoice.app

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame

class AudioChunksTest {
    @Test
    fun borrowsWholeRecordingsAndCopiesOnlyTheRequestedSamplesOtherwise() {
        val samples = floatArrayOf(1f, 2f, 3f)
        assertSame(samples, samples.audioWindow(0, samples.size))
        assertContentEquals(floatArrayOf(1f, 2f), samples.audioWindow(0, 2))
        assertContentEquals(floatArrayOf(3f), samples.audioWindow(2, 3))
    }

    @Test
    fun coversLongAudioWithoutOverlapOrLoss() {
        assertEquals(
            listOf(0..28, 29..57, 58..60),
            AudioChunks.ranges(totalSamples = 61, maxSamples = 29),
        )
        assertEquals(emptyList(), AudioChunks.ranges(totalSamples = 0, maxSamples = 29))
    }
}
