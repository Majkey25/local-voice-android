package cz.localvoice.app

import android.Manifest
import android.content.Context
import android.media.AudioRecord
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers.ClassParameter

class VoiceLabConsentTest : RecordingActivityTest("VOICE_LAB") {
    @Implements(WaveFile::class, isInAndroidSdk = false)
    class StagedWave {
        lateinit var onWritten: () -> Unit

        @Implementation
        fun write(file: File, samples: FloatArray, sampleRate: Int) {
            Shadow.directlyOn<Unit, WaveFile>(
                WaveFile, WaveFile::class.java, "write",
                ClassParameter.from(File::class.java, file),
                ClassParameter.from(FloatArray::class.java, samples),
                ClassParameter.from(Int::class.javaPrimitiveType, sampleRate),
            )
            runBlocking(Dispatchers.Main) { onWritten() }
        }
    }

    private val preferences = context.getSharedPreferences(VoiceAccessibilityService.PREFERENCES, Context.MODE_PRIVATE)
    private val reference = VoiceProfileStore.referenceFile(context)
    private val temporary = File(reference.parentFile, "reference.wav.part")

    private fun toggleConfirmation() {
        assertTrue(action()())
    }

    private fun record() {
        toggleConfirmation()
        input.prefixChunks = AudioCapture.SAMPLE_RATE * 30 / input.sampleCount
        startRecording("Record voice reference")
    }

    private fun finishRecording() {
        finishAudio()
        assertFalse(temporary.exists())
    }

    @Test
    fun withdrawingConsentBeforeAutoStopDiscardsRecording() {
        record()
        toggleConfirmation()
        finishRecording()
        assertFalse(reference.exists(), "A withdrawn recording was saved")
        assertFalse(preferences.contains("voice_consent"))
        assertFalse(preferences.contains("voice_consent_at"))
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    @Config(shadows = [StagedWave::class])
    fun withdrawalDuringWriteDiscardsTheTemporaryFile() {
        record()
        val withdraw = action()
        var withdrawn = false
        Shadow.extract<StagedWave>(WaveFile).onWritten = {
            assertEquals(44L + AudioCapture.SAMPLE_RATE * 30 * 2, temporary.length())
            withdrawn = withdraw()
        }
        finishRecording()
        assertTrue(withdrawn)
        assertFalse(reference.exists())
        assertFalse(preferences.contains("voice_consent"))
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun withdrawalWhileManualStopWaitsForAudioKeepsThePreviousReference() {
        runBlocking {
            val previous = FloatArray(AudioCapture.SAMPLE_RATE * 10) { -0.5f }
            VoiceProfileStore.save(context, previous, VoiceConsent.EXPLICIT_PERMISSION)
        }
        val before = reference.readBytes()
        val consentAt = preferences.getLong("voice_consent_at", 0)
        record()
        click("Stop and save")
        toggleConfirmation()
        finishRecording()
        assertTrue(before.contentEquals(reference.readBytes()), "Previous WAV was overwritten")
        assertEquals(VoiceConsent.EXPLICIT_PERMISSION.value, preferences.getString("voice_consent", null))
        assertEquals(consentAt, preferences.getLong("voice_consent_at", 0))
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun leavingVoiceLabDuringRecordingDiscardsTheSample() {
        record()
        controller.pause().stop()
        finishRecording()
        assertFalse(reference.exists())
        assertFalse(preferences.contains("voice_consent"))
    }

    @Test
    fun losingMicrophoneAccessWhilePausedStopsVoiceLabCapture() {
        record()
        controller.pause()
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        controller.resume()
        assertEquals(AudioRecord.RECORDSTATE_STOPPED, input.recorder.recordingState)
        finishRecording()
        assertFalse(reference.exists())
        assertFalse(preferences.contains("voice_consent"))
    }

    @Test
    fun losingMicrophoneAccessDuringTheLastReadDiscardsTheSample() {
        record()
        click("Stop and save")
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        finishRecording()
        assertFalse(reference.exists())
        assertFalse(preferences.contains("voice_consent"))
    }

    @Test
    fun backWhileStopIsPendingCancelsTheSave() {
        record()
        click("Stop and save")
        click("Back")
        finishRecording()
        assertFalse(reference.exists())
        assertFalse(preferences.contains("voice_consent"))
    }

    @Test
    fun repeatedStopWhileWaitingForAudioSavesOnce() {
        record()
        val stop = action("Stop and save")
        stop()
        stop()
        finishRecording()
        assertEquals(VoiceConsent.OWN_VOICE.value, preferences.getString("voice_consent", null))
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test
    fun switchingConsentBeforeQueuedAutoStopRequiresANewConfirmationAndRecording() {
        record()
        val switch = action("I have explicit permission")
        input.queueAutoStop()
        switch()
        finishRecording()
        assertFalse(reference.exists())
        assertFalse(preferences.contains("voice_consent"))
        input = PendingAudioRead(-16_384)
        record()
        finishRecording()
        assertEquals(44L + AudioCapture.SAMPLE_RATE * 30 * 2, reference.length())
        assertEquals(VoiceConsent.EXPLICIT_PERMISSION.value, preferences.getString("voice_consent", null))
        assertEquals(1, ShadowToast.shownToastCount())
    }
}
