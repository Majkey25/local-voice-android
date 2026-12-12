package cz.localvoice.app

import android.app.Application
import android.content.res.AssetManager
import android.os.Looper
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import com.k2fsa.sherpa.onnx.OfflineStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = RecognitionLifecycleTest.Model::class,
    shadows = [
        RecognitionLifecycleTest.Recognizer::class,
        RecognitionLifecycleTest.Stream::class,
        RecognitionLifecycleTest.Editor::class,
    ],
)
@LooperMode(LooperMode.Mode.PAUSED)
class RecognitionLifecycleTest {
    class Model : Application() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val events = LinkedBlockingQueue<String>()

        fun blockNativeCall(event: String) {
            events.add(event)
            entered.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
        }
    }

    @Implements(SemanticEngine::class, isInAndroidSdk = false)
    class Editor {
        private val model = RuntimeEnvironment.getApplication() as Model

        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
        }

        @Implementation
        suspend fun edit(transcript: String, selection: String, profile: UserProfile): EditPlan {
            model.blockNativeCall("edit")
            model.events.add("edit finished")
            return EditPlan(EditAction.INSERT, transcript, "edited")
        }

        @Implementation
        fun close() {
            model.events.add("editor released")
        }
    }

    @Implements(OfflineStream::class, isInAndroidSdk = false)
    class Stream {
        @Implementation
        fun __constructor__(ptr: Long) = Unit

        @Implementation
        fun acceptWaveform(samples: FloatArray, sampleRate: Int) = Unit

        @Implementation
        fun release() {
            (RuntimeEnvironment.getApplication() as Model).events.add("stream released")
        }

        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
        }
    }

    @Implements(OfflineRecognizer::class, isInAndroidSdk = false)
    class Recognizer {
        private val model = RuntimeEnvironment.getApplication() as Model
        private lateinit var language: String
        private var closed = false

        @Implementation
        fun __constructor__(assets: AssetManager?, config: OfflineRecognizerConfig) {
            language = config.modelConfig.whisper.language
            check(language != "cs") { "Model unavailable" }
        }

        @Implementation
        fun createStream(): OfflineStream {
            check(!closed) { "Recognizer already closed" }
            return OfflineStream(0L)
        }

        @Implementation
        fun decode(stream: OfflineStream) = model.blockNativeCall("decode $language")

        @Implementation
        fun getResult(stream: OfflineStream) =
            OfflineRecognizerResult(language, emptyArray(), floatArrayOf(), language, "", "", floatArrayOf())

        @Implementation
        fun release() {
            closed = true
            model.events.add("release $language")
        }

        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
        }
    }

    private val controller = Robolectric.buildService(VoiceAccessibilityService::class.java).create()
    private val service = controller.get()
    private val model = service.applicationContext as Model
    private val speech = floatArrayOf(0.1f)

    private fun assertEvents(vararg expected: String) {
        for (event in expected) assertEquals(event, model.events.poll(5, TimeUnit.SECONDS))
        assertTrue(model.events.isEmpty())
    }

    private fun interruptDuringDecode() {
        val longSpeech = FloatArray(AudioCapture.SAMPLE_RATE * 30) { 0.1f }
        service.processRecording({ service.recognize(longSpeech) })
        assertTrue(model.entered.await(5, TimeUnit.SECONDS))
        service.onInterrupt()
    }

    @Test
    fun destroyAfterInterruptWaitsForNativeDecodeWithoutPublishingItsResult() {
        try {
            interruptDuringDecode()
            controller.destroy()
            assertEvents("decode en")
        } finally {
            model.resume.countDown()
        }
        assertEvents("stream released", "release en")
        runBlocking { assertFailsWith<CancellationException> { service.recognize(speech) } }
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun destroyDuringSemanticEditingReleasesTheEditorOnlyAfterItReturns() {
        try {
            service.processRecording({ "raw" })
            assertTrue(model.entered.await(5, TimeUnit.SECONDS))
            controller.destroy()
            assertEvents("edit")
        } finally {
            model.resume.countDown()
        }
        assertEvents("edit finished", "editor released")
    }

    @Test
    fun newLanguageWaitsForInterruptedDecodeBeforeReplacingTheRecognizer() {
        try {
            interruptDuringDecode()
            UserSettings.save(service, UserSettings.load(service, "de-DE"))
            runBlocking(Dispatchers.Default) {
                val next = async(start = CoroutineStart.UNDISPATCHED) { service.recognize(speech) }
                assertFalse(next.isCompleted)
                assertEvents("decode en")
                model.resume.countDown()
                assertEquals("de", next.await())
            }
        } finally {
            model.resume.countDown()
            controller.destroy()
        }
        assertEvents("stream released", "release en", "decode de", "stream released", "release de")
    }

    @Test
    fun failedLanguageSwitchRebuildsThePreviousRecognizer() = runBlocking {
        model.resume.countDown()
        try {
            val original = UserSettings.load(service)
            assertEquals("en", service.recognize(speech))
            UserSettings.save(service, original.copy(languageTag = "cs-CZ"))
            assertFailsWith<IllegalStateException> { service.recognize(speech) }
            UserSettings.save(service, original)
            assertEquals("en", service.recognize(speech))
        } finally {
            controller.destroy()
        }
        assertEvents("decode en", "stream released", "release en", "decode en", "stream released", "release en")
    }
}
