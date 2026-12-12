package cz.localvoice.app

import android.Manifest
import android.media.AudioRecord
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.job
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(
    application = RecognitionLifecycleTest.Model::class,
    shadows = [
        DictationLifecycleTest.ReadyPack::class,
        RecognitionLifecycleTest.Recognizer::class,
        RecognitionLifecycleTest.Stream::class,
    ],
)
class CalibrationLifecycleTest : RecordingActivityTest("CALIBRATION") {
    private val model = context as RecognitionLifecycleTest.Model

    @Test
    fun backgroundStopsTheRecorderBeforeTheReadReturnsAndRequiresAnExplicitRestart() {
        startRecording("Start calibration")
        controller.pause().stop()
        assertEquals(AudioRecord.RECORDSTATE_STOPPED, input.recorder.recordingState)
        finishAudio()
        controller.restart().start().resume()
        assertTrue("Start calibration" in displayedText())
        assertTrue(model.events.isEmpty())
    }

    @Test
    fun replacingTheActivityDiscardsTheOldRecording() {
        startRecording("Start calibration")
        controller.recreate()
        assertEquals(AudioRecord.RECORDSTATE_STOPPED, input.recorder.recordingState)
        finishAudio()
        assertTrue(model.events.isEmpty())
    }

    @Test
    fun losingMicrophoneAccessWhilePausedDiscardsTheRecording() {
        startRecording("Start calibration")
        controller.pause()
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        controller.resume()
        assertEquals(AudioRecord.RECORDSTATE_STOPPED, input.recorder.recordingState)
        finishAudio()
        assertTrue("Start calibration" in displayedText())
        assertTrue("Microphone permission is required for calibration." in displayedText())
    }

    @Test
    fun stopAfterPermissionLossDoesNotAnalyzeTheSample() {
        input.prefixChunks = AudioCapture.SAMPLE_RATE * 30 / input.sampleCount
        model.resume.countDown()
        startRecording("Start calibration")
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        click("Stop and analyze")
        finishAudio()
        assertTrue(model.events.isEmpty())
        assertTrue("Microphone permission is required for calibration." in displayedText())
    }

    @Test
    fun losingPermissionDuringTheLastReadPreventsDecoding() {
        input.prefixChunks = AudioCapture.SAMPLE_RATE * 30 / input.sampleCount
        model.resume.countDown()
        startRecording("Start calibration")
        click("Stop and analyze")
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        finishAudio()
        assertTrue(model.events.isEmpty())
        assertTrue("Microphone permission is required for calibration." in displayedText())
    }

    @Test
    fun backDuringManualStopDiscardsThePendingResult() {
        startRecording("Start calibration")
        click("Stop and analyze")
        click("Back")
        finishAudio()
        click("Calibrate voice recognition")
        assertTrue("Start calibration" in displayedText())
        assertFalse("Read for at least 30 seconds for reliable calibration" in displayedText())
    }

    @Test
    fun cancelledManualStopAllowsAnotherRecordingBeforeTheOldReadReturns() {
        startRecording("Start calibration")
        val old = input
        try {
            click("Stop and analyze")
            click("Back")
            click("Calibrate voice recognition")
            assertTrue("Start calibration" in displayedText())
            input = PendingAudioRead(-16_384)
            startRecording("Start calibration")
        } finally {
            old.resume.countDown()
        }
        assertEquals(AudioRecord.RECORDSTATE_RECORDING, input.recorder.recordingState)
        click("Stop and analyze")
        finishAudio()
        assertEquals(AudioRecord.STATE_UNINITIALIZED, old.recorder.state)
        assertTrue("Read for at least 30 seconds for reliable calibration" in displayedText())
    }

    @Test
    fun repeatedManualStopAnalyzesOnceAndKeepsTheReportForReview() {
        input.prefixChunks = AudioCapture.SAMPLE_RATE * 30 / input.sampleCount
        model.resume.countDown()
        startRecording("Start calibration")
        val stop = action("Stop and analyze")
        stop()
        stop()
        finishAudio()
        assertEquals(1, model.events.count { it == "release en" })
        assertTrue("Sample accuracy" in displayedText())
        assertFalse("Recording is already active" in displayedText())
        assertTrue(UserSettings.load(context).dictionary.isEmpty())
        controller.pause().stop().restart().start().resume()
        assertTrue("Sample accuracy" in displayedText())
    }

    @Test
    fun cancelledAutoStopCannotPublishOverANewManualStop() {
        input.prefixChunks = AudioCapture.SAMPLE_RATE * 120 / input.sampleCount
        startRecording("Start calibration")
        input.resume.countDown()
        awaitAudio { input.recorder.state == AudioRecord.STATE_UNINITIALIZED }
        val previous = controller.get().lifecycleScope.coroutineContext.job.children.toList()
        try {
            assertTrue(model.entered.await(5, TimeUnit.SECONDS))
            click("Back")
            click("Calibrate voice recognition")
            assertTrue("Start calibration" in displayedText())
            input = PendingAudioRead(-16_384)
            startRecording("Start calibration")
            click("Stop and analyze")
        } finally {
            model.resume.countDown()
        }
        awaitAudio { previous.all { it.isCompleted } }
        assertTrue("Analyzing locally…" in displayedText())
        finishAudio()
        assertFalse("Sample accuracy" in displayedText())
        assertTrue("Read for at least 30 seconds for reliable calibration" in displayedText())
        assertEquals(1, model.events.count { it == "decode en" })
    }
}
