package cz.localvoice.app

import android.app.Activity
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccessibilityFieldTest {
    private val controller = Robolectric.buildActivity(Activity::class.java).create()
    private val field = EditText(controller.get()).apply {
        inputType = InputType.TYPE_CLASS_TEXT
        controller.get().setContentView(this)
        controller.start().resume().visible().windowFocusChanged(true)
        requestFocus()
    }

    @After
    fun tearDown() = controller.close()

    private fun facts() = assertNotNull(field.createAccessibilityNodeInfo().toFacts())

    @Test
    fun dictatingIntoAnEmptyFieldDoesNotInsertTheHint() {
        field.hint = "Write a message"
        field.setSelection(0)
        val before = facts()
        assertTrue(FieldTargetPolicy.isSupported(before, emptySet()))
        val plan = EditPlan.rawFallback("Hello", hasSelection = false, reason = "dictation")

        val result = TextEditor.apply(before.text, before.selectionStart, before.selectionEnd, plan)

        assertEquals(TextEditResult("Hello", 5), result)
        assertEquals("", before.text)
    }

    @Test
    fun typingTheLiteralHintInvalidatesTheEmptySnapshot() {
        field.hint = "Subject"
        field.setSelection(0)
        val empty = FieldSnapshot.from(facts())

        field.setText("Subject")
        field.setSelection(field.length())
        val typed = facts()

        assertEquals("Subject", typed.text)
        assertFalse(FieldTargetPolicy.isFresh(empty, typed))
    }

    @Test
    fun backwardSelectionKeepsItsRangeForEditingAndUndo() {
        field.setText("Call Sam today")
        field.setSelection(8, 5)
        val node = field.createAccessibilityNodeInfo()
        assertEquals(8, node.textSelectionStart)
        assertEquals(5, node.textSelectionEnd)
        val selected = FieldSnapshot.from(assertNotNull(node.toFacts()))

        assertEquals("Sam", selected.selectedText)
        val before = selected.facts
        val replacement = EditPlan(EditAction.REPLACE_SELECTION, "Jo", "rewrite")
        val result = TextEditor.apply(before.text, before.selectionStart, before.selectionEnd, replacement)
        assertEquals(TextEditResult("Call Jo today", 7), result)
        field.setSelection(5, 8)
        assertFalse(FieldTargetPolicy.isFresh(selected, facts()))
        field.setSelection(8)
        assertFalse(FieldTargetPolicy.isFresh(selected, facts()))

        val restored = field.performAccessibilityAction(
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            before.selectionArguments(),
        )
        assertTrue(restored)
        assertEquals(5, field.selectionStart)
        assertEquals(8, field.selectionEnd)
    }

    @Test
    fun invalidOffsetsCannotTurnIntoASelection() {
        field.setText("Keep this")
        val node = field.createAccessibilityNodeInfo()
        node.setTextSelection(-1, 0)
        assertNull(node.toFacts())
        node.setTextSelection(field.length() + 1, 0)
        assertNull(node.toFacts())
    }
}
