package cz.localvoice.app

import android.graphics.Rect
import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo

data class FieldFacts(
    val packageName: String,
    val windowId: Int,
    val viewId: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val text: String,
    val selectionStart: Int,
    val selectionEnd: Int,
    val editable: Boolean,
    val enabled: Boolean,
    val visible: Boolean,
    val password: Boolean,
    val inputType: Int,
    // Direction matters for freshness. Android's set-selection action needs ordered bounds.
    val selectionReversed: Boolean = false,
)

internal fun AccessibilityNodeInfo.toFacts(): FieldFacts? {
    val value = if (isShowingHintText) "" else text?.toString().orEmpty()
    if (value.length > MAX_FIELD_CHARS) return null
    val anchor = textSelectionStart
    val caret = textSelectionEnd
    val useFieldEnd = value.isEmpty() || (anchor == -1 && caret == -1)
    if (!useFieldEnd && (anchor !in 0..value.length || caret !in 0..value.length)) return null
    val bounds = Rect().also(::getBoundsInScreen)
    return FieldFacts(
        packageName = packageName?.toString().orEmpty(),
        windowId = windowId,
        viewId = viewIdResourceName,
        left = bounds.left,
        top = bounds.top,
        right = bounds.right,
        bottom = bounds.bottom,
        text = value,
        selectionStart = if (useFieldEnd) value.length else minOf(anchor, caret),
        selectionEnd = if (useFieldEnd) value.length else maxOf(anchor, caret),
        selectionReversed = !useFieldEnd && anchor > caret,
        editable = isEditable,
        enabled = isEnabled,
        visible = isVisibleToUser,
        password = isPassword,
        inputType = inputType,
    )
}

internal fun FieldFacts.selectionArguments(): Bundle = Bundle().apply {
    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, selectionStart)
    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, selectionEnd)
}

data class FieldSnapshot(
    val facts: FieldFacts,
    val selectedText: String,
) {
    companion object {
        fun from(facts: FieldFacts): FieldSnapshot {
            require(facts.text.length <= MAX_FIELD_CHARS) { "Field is too long" }
            require(facts.selectionStart in 0..facts.selectionEnd && facts.selectionEnd <= facts.text.length) {
                "Invalid field selection"
            }
            return FieldSnapshot(
                facts = facts,
                selectedText = facts.text.substring(facts.selectionStart, facts.selectionEnd),
            )
        }
    }
}

object FieldTargetPolicy {
    fun isSupported(facts: FieldFacts, excludedPackages: Set<String>): Boolean {
        val inputClass = facts.inputType and InputType.TYPE_MASK_CLASS
        val variation = facts.inputType and InputType.TYPE_MASK_VARIATION
        val passwordVariation = inputClass == InputType.TYPE_CLASS_TEXT && when (variation) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            -> true
            else -> false
        }
        return facts.editable && facts.enabled && facts.visible && !facts.password &&
            !passwordVariation && facts.packageName !in excludedPackages &&
            inputClass == InputType.TYPE_CLASS_TEXT
    }

    fun isFresh(snapshot: FieldSnapshot, current: FieldFacts): Boolean = snapshot.facts == current
}

internal const val MAX_FIELD_CHARS = 100_000
