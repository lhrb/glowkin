package dev.lhrb.app.glowkin

import android.content.Context
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.text.method.ArrowKeyMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewStructure
import android.view.accessibility.AccessibilityNodeInfo
import android.view.autofill.AutofillValue
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.core.widget.doAfterTextChanged

@Composable
internal fun PiDraftComposer(
    draft: String,
    canEdit: Boolean,
    syncing: Boolean,
    expanded: Boolean,
    onDraftChange: (String, String) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    modifier: Modifier,
    focusRequest: Int = 0,
    argumentInput: Boolean = false,
    commandSearch: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val verticalPadding = with(LocalDensity.current) { 6.dp.roundToPx() }
    val localEdits = remember { mutableIntStateOf(0) }
    // Reconcile rejected edits too, but read this counter in composition so the native view
    // cannot render an old draft before Compose publishes the result of an accepted edit.
    val renderDraft = remember(draft, canEdit, syncing, localEdits.intValue) {
        { editor: DraftEditor -> editor.render(draft, canEdit, syncing) }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            DraftEditor(context).apply {
                typeface = ResourcesCompat.getFont(context, R.font.ibm_plex_sans_regular)
            }
        },
        update = { editor ->
            editor.inputHint = when {
                argumentInput -> "Arguments (optional)"
                commandSearch -> "Search commands"
                else -> "Message Pi"
            }
            editor.setOnFocusChangeListener { _, hasFocus -> onFocusChange(hasFocus) }
            editor.onDraftChange = null
            renderDraft(editor)
            editor.gravity = if (expanded) Gravity.TOP or Gravity.START else Gravity.CENTER
            editor.setPadding(0, verticalPadding, 0, verticalPadding)
            editor.setTextColor(colors.onSurface.toArgb())
            editor.setHintTextColor(colors.onSurfaceVariant.toArgb())
            editor.highlightColor = colors.primaryContainer.toArgb()
            editor.setTextSize(TypedValue.COMPLEX_UNIT_SP, typography.bodyLarge.fontSize.value)
            if (canEdit) editor.onDraftChange = { before, text ->
                onDraftChange(before, text)
                localEdits.intValue++
            }
            if (canEdit && !syncing) editor.handleFocusRequest(focusRequest)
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
    var inputHint = "Message Pi"
        set(value) {
            if (field == value) return
            field = value
            hint = value
        }
    private var lastFocusRequest = 0
    private var previousText = ""
    private var syncing = false
    private var reviewingDraft = false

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
        maxLines = 10
        hint = "Message Pi"
        background = null
        doAfterTextChanged {
            val before = previousText
            previousText = it.toString()
            if (before != previousText) {
                reviewingDraft = false
                if (onDraftChange != null && isFocused) revealEditedLine()
            }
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
                // Leaving selectable mode clears the movement method, even with a key listener.
                movementMethod = ArrowKeyMovementMethod.getInstance()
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

    fun handleFocusRequest(request: Int) {
        if (request == lastFocusRequest) return
        lastFocusRequest = request
        if (requestFocus()) SoftwareKeyboardControllerCompat(this).show()
    }

    private fun revealEditedLine() {
        val textLayout = layout ?: return
        val caret = selectionEnd
        if (caret < 0 || textLayout.lineCount <= maxLines) return
        val viewport = height - extendedPaddingTop - extendedPaddingBottom
        if (viewport <= 0) return

        // The text layout already contains the edit. Don't wait for a Compose layout pass
        // to reveal the new line when the editor has reached its height cap.
        val line = textLayout.getLineForOffset(caret)
        val top = textLayout.getLineTop(line)
        val bottom = textLayout.getLineBottom(line)
        val target = when {
            top < scrollY -> top
            bottom > scrollY + viewport -> bottom - viewport
            else -> return
        }
        scrollTo(scrollX, target)
    }

    override fun moveCursorToVisibleOffset(): Boolean {
        // A scroll gesture reviews the draft without moving the insertion point.
        reviewingDraft = true
        return false
    }

    override fun bringPointIntoView(offset: Int): Boolean =
        !reviewingDraft && super.bringPointIntoView(offset)

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        reviewingDraft = false
        super.onSelectionChanged(selStart, selEnd)
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        // Whole-field actions such as accessibility Set text bypass the existing editable buffer.
        if (!syncing) super.setText(text, type)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.hintText = if (inputHint == "Message Pi") "Draft" else hint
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
