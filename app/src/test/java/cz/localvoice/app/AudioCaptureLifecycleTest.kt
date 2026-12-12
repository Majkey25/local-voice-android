package cz.localvoice.app

import android.Manifest
import android.media.AudioRecord
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowPausedLooper

internal class PendingAudioRead(private val sample: Short) : ShadowAudioRecord.AudioRecordSource {
    val sampleCount = 4_096
    var prefixChunks = 0
    var result: () -> Int = { sampleCount }
    val entered = CountDownLatch(1)
    val resume = CountDownLatch(1)
    lateinit var recorder: AudioRecord

    fun install() {
        ShadowAudioRecord.setSourceProvider {
            recorder = it
            this
        }
    }

    fun queueAutoStop(): ShadowPausedLooper {
        val main = shadowOf(Looper.getMainLooper()) as ShadowPausedLooper
        main.idle()
        resume.countDown()
        main.poll(5_000)
        assertFalse(main.isIdle)
        return main
    }

    override fun readInShortArray(buffer: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
        assertTrue(size >= sampleCount)
        buffer.fill(sample, offset, offset + sampleCount)
        if (prefixChunks > 0) {
            prefixChunks--
            return sampleCount
        }
        entered.countDown()
        assertTrue(resume.await(5, TimeUnit.SECONDS))
        return result()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class AudioCaptureLifecycleTest {
    private val capture = AudioCapture(120) { 8_000 }
    private val old = PendingAudioRead(-16_384)
    private val next = PendingAudioRead(16_384)

    private fun start(input: PendingAudioRead, scope: CoroutineScope, onAutoStop: () -> Unit = {}) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        input.install()
        capture.start(context, scope, onAutoStop)
        assertTrue(input.entered.await(5, TimeUnit.SECONDS))
    }

    @After
    fun tearDown() {
        capture.cancel()
        old.resume.countDown()
        next.resume.countDown()
        ShadowAudioRecord.clearSource()
    }

    @Test
    fun deadMicrophoneRequestsStopAndRejectsEarlierSpeech() = runBlocking {
        old.prefixChunks = 1
        old.result = { AudioRecord.ERROR_DEAD_OBJECT }
        var stops = 0
        start(old, this) { stops++ }
        old.queueAutoStop().idle()
        assertEquals(1, stops)
        assertFalse(capture.isRunning)
        val error = assertFailsWith<IllegalStateException> { capture.stop() }
        assertEquals("Recording was interrupted. Please try again.", error.message)
        assertEquals(AudioRecord.STATE_UNINITIALIZED, old.recorder.state)
    }

    @Test
    fun durationLimitStillDeliversTheCompleteBoundedRecording() = runBlocking {
        val limit = 120 * AudioCapture.SAMPLE_RATE
        old.prefixChunks = limit / old.sampleCount
        var stops = 0
        start(old, this) { stops++ }
        old.queueAutoStop().idle()
        assertEquals(1, stops)
        assertEquals(limit, capture.stop().size)
    }

    @Test
    fun deliberateStopCanEndWithAnEmptyRead() = runBlocking {
        old.prefixChunks = 1
        old.result = { 0 }
        start(old, this)
        val stopped = async(start = CoroutineStart.UNDISPATCHED) { capture.stop() }
        old.resume.countDown()
        val samples = stopped.await()
        assertEquals(old.sampleCount, samples.size)
        assertTrue(samples.all { it == -0.5f })
    }

    @Test
    fun cancellingBeforeTheFailureCallbackDoesNotStopTheNextRecording() = runBlocking {
        old.result = { AudioRecord.ERROR_INVALID_OPERATION }
        val previous = Job()
        var stops = 0
        start(old, CoroutineScope(previous)) { stops++ }
        val main = old.queueAutoStop()
        assertFalse(capture.isRunning)
        capture.cancel()
        previous.complete()
        start(next, this)
        try {
            main.idle()
            previous.join()
            assertEquals(0, stops)
            assertEquals(AudioRecord.STATE_UNINITIALIZED, old.recorder.state)
            assertEquals(AudioRecord.RECORDSTATE_RECORDING, next.recorder.recordingState)
        } finally {
            capture.cancel()
            next.resume.countDown()
        }
    }

    @Test
    fun exceptionDuringManualStopCannotReturnPartialSpeech() = runBlocking {
        old.prefixChunks = 1
        old.result = { throw IllegalStateException("private driver detail") }
        var uncaught: Throwable? = null
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner + CoroutineExceptionHandler { _, error -> uncaught = error })
        start(old, scope)
        val stopped = async(start = CoroutineStart.UNDISPATCHED) { runCatching { capture.stop() } }
        old.resume.countDown()
        val result = stopped.await()
        owner.cancelAndJoin()
        val failure = assertFailsWith<IllegalStateException> { result.getOrThrow() }
        assertEquals("Recording was interrupted. Please try again.", failure.message)
        assertNull(uncaught)
        assertEquals(AudioRecord.STATE_UNINITIALIZED, old.recorder.state)
    }

    @Test
    fun cancelledOwnerReleasesOnlyAfterTheReadExitsAndAllowsRestart() = runBlocking {
        val owner = Job()
        start(old, CoroutineScope(owner))
        owner.cancel()
        assertEquals(AudioRecord.STATE_INITIALIZED, old.recorder.state)
        old.resume.countDown()
        owner.join()
        assertFalse(capture.isRunning)
        assertEquals(AudioRecord.STATE_UNINITIALIZED, old.recorder.state)
        start(next, this)
        capture.cancel()
        next.resume.countDown()
    }

    @Test
    fun cancelledReadCannotAddSamplesToTheNextRecording() = runBlocking {
        val previous = Job()
        start(old, CoroutineScope(previous))
        capture.cancel()
        assertEquals(AudioRecord.RECORDSTATE_STOPPED, old.recorder.recordingState)
        assertEquals(AudioRecord.STATE_INITIALIZED, old.recorder.state)
        start(next, this)
        val stopped = async(start = CoroutineStart.UNDISPATCHED) { capture.stop() }
        previous.complete()
        old.resume.countDown()
        previous.join()
        next.resume.countDown()
        val samples = stopped.await()
        assertEquals(next.sampleCount, samples.size)
        assertTrue(samples.all { it == 0.5f })
        assertEquals(AudioRecord.STATE_UNINITIALIZED, old.recorder.state)
        assertEquals(AudioRecord.STATE_UNINITIALIZED, next.recorder.state)
    }

    @Test
    fun cancelledStopCannotReleaseTheNextRecorder() = runBlocking {
        start(old, this)
        val stopped = async(start = CoroutineStart.UNDISPATCHED) { runCatching { capture.stop() } }
        capture.cancel()
        start(next, this)
        old.resume.countDown()
        try {
            val result = stopped.await()
            assertEquals(AudioRecord.STATE_INITIALIZED, next.recorder.state)
            assertEquals(AudioRecord.RECORDSTATE_RECORDING, next.recorder.recordingState)
            assertFailsWith<CancellationException> { result.getOrThrow() }
            assertTrue(capture.isRunning)
        } finally {
            capture.cancel()
            next.resume.countDown()
        }
    }
}
