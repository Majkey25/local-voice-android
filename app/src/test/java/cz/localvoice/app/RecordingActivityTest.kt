package cz.localvoice.app

import android.Manifest
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowPausedLooper
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class)
abstract class RecordingActivityTest(private val initialScreen: String) {
    protected val context = RuntimeEnvironment.getApplication()
    protected val controller = Robolectric.buildActivity(MainActivity::class.java)
    private val activity = controller.get()
    private val main = shadowOf(Looper.getMainLooper()) as ShadowPausedLooper
    private val clock = BroadcastFrameClock()
    internal var input = PendingAudioRead(16_384)

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        controller.create()
        // Home loads the Java 21 LiteRT classes, which cannot run on the project's JDK 17.
        val screen = ReflectionHelpers.getField<MutableState<Enum<*>>>(activity, "screen\$delegate")
        screen.value = requireNotNull(screen.value.javaClass.enumConstants).single { it.name == initialScreen }
        WindowRecomposerPolicy.withFactory({
            it.createLifecycleAwareWindowRecomposer(Dispatchers.Main.immediate + clock)
        }) {
            controller.start().resume().visible()
        }
    }

    @After
    fun tearDown() {
        controller.close()
        input.resume.countDown()
        ShadowAudioRecord.clearSource()
    }

    private fun controls(): List<SemanticsNode> {
        Snapshot.sendApplyNotifications()
        main.idle()
        clock.sendFrame(System.nanoTime())
        main.idle()
        val root = (activity.window.decorView as ViewGroup).descendants.filterIsInstance<ViewRootForTest>().single()
        return root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
    }

    protected fun displayedText() = controls().flatMap { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    }

    protected fun action(label: String? = null): () -> Boolean {
        val config = controls().single {
            if (label == null) SemanticsProperties.ToggleableState in it.config
            else it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }.config
        assertFalse(SemanticsProperties.Disabled in config, "Disabled control: $label")
        return requireNotNull(config[SemanticsActions.OnClick].action)
    }

    protected fun click(label: String) {
        assertTrue(action(label)())
    }

    protected fun startRecording(label: String) {
        input.install()
        click(label)
        assertTrue(input.entered.await(5, TimeUnit.SECONDS))
    }

    protected fun awaitAudio(done: () -> Boolean) {
        while (!done()) {
            main.poll(5_000)
            assertFalse(main.isIdle, "Recording did not finish")
            main.idle()
        }
    }

    protected fun finishAudio() {
        val scope = activity.lifecycleScope.coroutineContext.job
        val handler = Handler(Looper.getMainLooper())
        // A cancelled read can detach from the scope before its recorder release callback runs.
        val pending = scope.children.toMutableSet()
        pending.forEach { job -> job.invokeOnCompletion { handler.post { pending.remove(job) } } }
        input.resume.countDown()
        awaitAudio { pending.isEmpty() && scope.children.none() }
        assertEquals(AudioRecord.STATE_UNINITIALIZED, input.recorder.state)
    }
}
