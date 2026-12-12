package cz.localvoice.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioRecord
import android.os.Looper
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [DictationLifecycleTest.FocusedNode::class])
@LooperMode(LooperMode.Mode.PAUSED)
@Suppress("DEPRECATION") // API 28 uses obtain() for accessibility nodes and events.
class DictationLifecycleTest {
    @Implements(ModelPack::class, isInAndroidSdk = false)
    class ReadyPack {
        @Implementation
        fun isReady(context: Context) = true
    }

    @Implements(AccessibilityNodeInfo::class)
    class FocusedNode : ShadowAccessibilityNodeInfo() {
        @RealObject lateinit var node: AccessibilityNodeInfo

        @Implementation
        fun findFocus(focus: Int): AccessibilityNodeInfo? =
            node.takeIf { focus == AccessibilityNodeInfo.FOCUS_INPUT && it.isFocused }
    }

    private val controller = Robolectric.buildService(VoiceAccessibilityService::class.java).create()
    private val service = controller.get()
    private val field = AccessibilityNodeInfo.obtain().apply {
        packageName = "example.notes"
        isEditable = true
        isEnabled = true
        isVisibleToUser = true
        inputType = InputType.TYPE_CLASS_TEXT
        text = "Draft "
        setTextSelection(6, 6)
    }
    private val cleanup = CompletableDeferred<EditPlan>()

    @Before
    fun setUp() {
        UserSettings.acceptAccessibilityDisclosure(service)
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).setRoot(field)
        shadowOf(service).setWindows(listOf(window))
        focus("body")
    }

    @After
    fun tearDown() {
        controller.destroy()
    }

    private fun focus(viewId: String?) {
        field.isFocused = viewId != null
        field.viewIdResourceName = viewId
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_FOCUSED))
    }

    private fun dictate(text: String = "raw", edit: suspend () -> EditPlan = { cleanup.await() }) {
        ReflectionHelpers.setField(service, "snapshot", FieldSnapshot.from(assertNotNull(field.toFacts())))
        service.processRecording({ text }) { _, _, _ -> edit() }
    }

    private fun assertInserted(expected: String) {
        shadowOf(Looper.getMainLooper()).idle()
        val action = shadowOf(field).performedActionsWithArgs.single {
            it.first == AccessibilityNodeInfo.ACTION_SET_TEXT
        }
        val inserted = action.second.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
        assertEquals(expected, inserted)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
    }

    private fun assertPreviewOnly(expected: String) {
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptyList(), shadowOf(field).performedActions)
        val dialog = assertNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(dialog.isShowing)
        assertTrue(shadowOf(dialog).message.endsWith(expected))
        assertFalse(service.getSystemService(ClipboardManager::class.java).hasPrimaryClip())
    }

    private fun assertNoResult() {
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptyList(), shadowOf(field).performedActions)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(0, ShadowToast.shownToastCount())
        assertFalse(service.getSystemService(ClipboardManager::class.java).hasPrimaryClip())
    }

    @Test
    @Config(shadows = [ReadyPack::class])
    fun emptyReadResetsTheMicrophoneAndDoesNotPublishPartialDictation() {
        shadowOf(service.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val input = PendingAudioRead(16_384).apply {
            prefixChunks = 1
            result = { 0 }
        }
        input.install()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            val bubble = ReflectionHelpers.getField<TextView>(service, "bubble")
            bubble.performClick()
            assertEquals("Finish recording", bubble.contentDescription)
            assertTrue(input.entered.await(5, TimeUnit.SECONDS))
            input.queueAutoStop().idle()
            assertEquals("Start local dictation", bubble.contentDescription)
            assertEquals(AudioRecord.STATE_UNINITIALIZED, input.recorder.state)
            assertTrue(ShadowToast.showedToast("Recording was interrupted. Please try again."))
            assertEquals(emptyList(), shadowOf(field).performedActions)
            assertNull(ShadowAlertDialog.getLatestAlertDialog())
            assertFalse(service.getSystemService(ClipboardManager::class.java).hasPrimaryClip())
        } finally {
            input.resume.countDown()
            ShadowAudioRecord.clearSource()
        }
    }

    @Test
    fun interruptDuringCleanupDoesNotInsertRawTextOrOfferCopy() {
        dictate()
        service.onInterrupt()
        assertNoResult()
    }

    @Test
    fun cleanupCancellationIsNotAProcessingError() {
        dictate()
        cleanup.cancel()
        assertNoResult()
    }

    @Test
    fun interruptedCleanupCannotOverwriteOrClearTheNextTarget() {
        lateinit var oldCleanup: Continuation<EditPlan>
        dictate { suspendCoroutine { oldCleanup = it } }
        service.onInterrupt()
        focus("subject")
        dictate("new")
        oldCleanup.resumeWithException(IllegalStateException("late failure"))
        cleanup.complete(EditPlan(EditAction.INSERT, "new", "cleaned"))
        assertInserted("Draft new")
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun returningToOriginalFieldAfterSwitchOnlyOffersPrivatePreview() {
        dictate()
        focus("subject")
        focus("body")
        cleanup.completeExceptionally(IllegalStateException("cleanup failed"))
        assertPreviewOnly("raw")
    }

    @Test
    fun restoringFocusCannotReenableASelectionRewrite() {
        field.setTextSelection(5, 0)
        dictate()
        focus(null)
        focus("body")
        cleanup.complete(EditPlan(EditAction.REPLACE_SELECTION, "Final", "rewrite"))
        assertPreviewOnly("Final")
    }

    @Test
    fun genuineCleanupFailureStillInsertsRawTranscriptIntoUnchangedField() {
        dictate()
        focus("body")
        cleanup.completeExceptionally(IllegalStateException("cleanup failed"))
        assertInserted("Draft raw")
        assertTrue(ShadowToast.showedToast(service.getString(R.string.raw_fallback_used)))
    }
}
