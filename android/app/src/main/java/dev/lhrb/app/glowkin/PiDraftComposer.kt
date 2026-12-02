package dev.lhrb.app.glowkin

import android.content.Context
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.ViewStructure
import android.view.accessibility.AccessibilityNodeInfo
import android.view.autofill.AutofillValue
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.widget.doAfterTextChanged

@Composable
internal fun PiDraftComposer(draft: String, canEdit: Boolean, syncing: Boolean, onDraftChange: (String, String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val padding = with(LocalDensity.current) { 12.dp.roundToPx() }
    var focused by remember { mutableStateOf(false) }
    val localEdits = remember { mutableIntStateOf(0) }
    // Reconcile rejected edits too, but read this counter in composition so the native view
    // cannot render an old draft before Compose publishes the result of an accepted edit.
    val renderDraft = remember(draft, canEdit, syncing, localEdits.intValue) {
        { editor: DraftEditor -> editor.render(draft, canEdit, syncing) }
    }

    Text("Draft", style = typography.labelLarge)
    AndroidView(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).border(
            1.dp, if (focused && canEdit) colors.primary else colors.outline, MaterialTheme.shapes.small,
        ),
        factory = { context ->
            DraftEditor(context).apply { setOnFocusChangeListener { _, hasFocus -> focused = hasFocus } }
        },
        update = { editor ->
            editor.onDraftChange = null
            renderDraft(editor)
            editor.setPadding(padding, padding, padding, padding)
            editor.setTextColor(colors.onSurface.toArgb())
            editor.highlightColor = colors.primary.copy(alpha = 0.3f).toArgb()
            editor.setTextSize(TypedValue.COMPLEX_UNIT_SP, typography.bodyLarge.fontSize.value)
            if (canEdit) editor.onDraftChange = { before, text ->
                onDraftChange(before, text)
                localEdits.intValue++
            }
        },
    )
}

// Compose's value-based fields expose draft values to semantic autofill even without hints.
private class DraftEditor(context: Context) : EditText(context) {
    private val draftKeys = run {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        keyListener
    }
    var onDraftChange: ((String, String) -> Unit)? = null
    private var previousText = ""
    private var syncing = false

    init {
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        // FLAG_SECURE blocks window capture; the per-view Content Capture switch starts at API 30.
        if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO
        isSaveEnabled = false
        // Block changes to the editable buffer without restarting the keyboard during routine sync.
        filters = arrayOf(InputFilter { _, _, _, dest, start, end ->
            if (syncing) dest.subSequence(start, end) else null
        })
        imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        maxLines = 4
        background = null
        doAfterTextChanged {
            val before = previousText
            previousText = it.toString()
            onDraftChange?.invoke(before, previousText)
        }
    }

    fun render(draft: String, canEdit: Boolean, syncing: Boolean) {
        this.syncing = false // Allow only this authoritative render to replace the draft.
        val keepEditor = canEdit || syncing
        showSoftInputOnFocus = canEdit
        if (keepEditor != (keyListener != null)) {
            val wasFocused = hasFocus()
            val start = selectionStart
            val end = selectionEnd
            if (keepEditor) {
                setTextIsSelectable(false)
                keyListener = draftKeys
                isFocusableInTouchMode = true
            } else {
                keyListener = null
                setTextIsSelectable(true)
            }
            // Changing selectability resets native focus and selection.
            if (wasFocused && !hasFocus()) requestFocus()
            if (start >= 0 && end >= 0) setSelection(start, end)
        }
        isCursorVisible = keepEditor
        if (text.toString() != draft) setTextKeepState(draft)
        this.syncing = syncing
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        // Whole-field actions such as accessibility Set text bypass the existing editable buffer.
        if (!syncing) super.setText(text, type)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.hintText = "Draft"
        if (syncing) {
            info.isEditable = false
            info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT)
            info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CUT)
            info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
        }
    }

    override fun getAutofillType() = AUTOFILL_TYPE_NONE
    override fun autofill(value: AutofillValue) = Unit
    override fun getAutofillValue(): AutofillValue? = null
    override fun onProvideAutofillStructure(structure: ViewStructure, flags: Int) = Unit
}
