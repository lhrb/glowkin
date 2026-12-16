package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import android.os.Build
import android.os.Parcelable
import android.text.InputType
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.view.autofill.AutofillValue
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PiDraftComposerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val draft = mutableStateOf("PC draft")
    private val canEdit = mutableStateOf(true)
    private val syncing = mutableStateOf(false)
    private val offline = mutableStateOf(false)
    private val messages = mutableStateOf(emptyList<PiChatMessage>())
    private val changes = mutableListOf<String>()

    @Test fun keyboardUsesOrdinaryMultilineTextWithoutLearningOrSubmit() {
        showComposer()
        focusComposer()
        compose.runOnIdle {
            val info = EditorInfo()
            val field = compose.activity.window.decorView.findFocus()
            assertNotNull(field.onCreateInputConnection(info))
            assertEquals(InputType.TYPE_CLASS_TEXT, info.inputType and InputType.TYPE_MASK_CLASS)
            assertEquals(InputType.TYPE_TEXT_VARIATION_NORMAL, info.inputType and InputType.TYPE_MASK_VARIATION)
            assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
            assertEquals(EditorInfo.IME_ACTION_NONE, info.imeOptions and EditorInfo.IME_MASK_ACTION)
            assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        }
    }

    @Test fun editorRejectsAutofillAndDoesNotExportOrSaveDraft() {
        showComposer()
        compose.runOnIdle {
            val field = editor()!!
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, field.importantForAutofill)
            assertEquals(View.AUTOFILL_TYPE_NONE, field.autofillType)
            assertNull(field.autofillValue)
            if (Build.VERSION.SDK_INT >= 30) {
                assertEquals(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO, field.importantForContentCapture)
            }
            assertEquals("Draft", field.createAccessibilityNodeInfo().hintText.toString())
            field.id = View.generateViewId()
            val saved = SparseArray<Parcelable>()
            field.saveHierarchyState(saved)
            assertEquals(0, saved.size())
            field.autofill(AutofillValue.forText("Synthetic autofill"))
            assertEquals("PC draft", field.text.toString())
            assertTrue(changes.isEmpty())
        }
    }

    @Test fun rejectedImeTextReconcilesEvenWhenThePcDraftIsUnchanged() {
        showComposer(acceptEdits = false)
        focusComposer()
        compose.runOnIdle {
            val field = editor()!!
            field.setSelection(field.length())
            field.onCreateInputConnection(EditorInfo())!!.commitText(" rejected", 1)
            assertEquals(listOf("PC draft rejected"), changes)
        }
        compose.runOnIdle { assertEquals("PC draft", editor()!!.text.toString()) }
    }

    @Test fun imeTextEditsTheDraftAcrossRefreshAndPausesForPcReconciliation() {
        showComposer()
        focusComposer()
        compose.runOnIdle {
            val field = editor()!!
            val input = field.onCreateInputConnection(EditorInfo())!!
            // Dispatch several IME updates before Compose can settle, including a selection edit.
            input.setSelection(0, 2)
            input.commitText("Pi", 1)
            input.setSelection(field.length(), field.length())
            input.commitText("\n", 1)
            input.commitText("First line", 1)
        }
        compose.runOnIdle {
            assertEquals("Pi draft\nFirst line", editor()!!.text.toString())
            messages.value = listOf(PiChatMessage("reply", PiChatRole.ASSISTANT, "Live update"))
            canEdit.value = false
            syncing.value = true
        }
        compose.runOnIdle {
            val field = editor()!!
            assertTrue(field.hasFocus())
            assertEquals(field.length(), field.selectionStart)
            assertFalse(field.createAccessibilityNodeInfo().isEditable)
            val input = field.onCreateInputConnection(EditorInfo())!!
            input.commitText("blocked", 1)
            input.deleteSurroundingText(1, 0)
            input.setSelection(0, field.length())
            input.commitText("blocked replacement", 1)
            field.setText("blocked whole-field action")
            assertEquals("Pi draft\nFirst line", field.text.toString())
            assertEquals(3, changes.size)
            input.setSelection(field.length(), field.length())
            syncing.value = false
            canEdit.value = true
        }
        compose.runOnIdle {
            val field = editor()!!
            assertTrue(field.hasFocus())
            assertEquals(field.length(), field.selectionStart)
            field.onCreateInputConnection(EditorInfo())!!.commitText("\nSecond line", 1)
            assertEquals(listOf("Pi draft", "Pi draft\n", "Pi draft\nFirst line", "Pi draft\nFirst line\nSecond line"), changes)
            canEdit.value = false
            draft.value = "PC wins"
        }
        compose.runOnIdle {
            val field = editor()!!
            assertEquals("PC wins", field.text.toString())
            assertNull(field.onCreateInputConnection(EditorInfo()))
            canEdit.value = true
        }
        compose.runOnIdle {
            assertEquals("PC wins", editor()!!.text.toString())
            assertEquals(4, changes.size)
            assertNotNull(editor()!!.onCreateInputConnection(EditorInfo()))
        }
    }

    @Test fun staleUiFrameAndDisconnectPreserveNativeComposition() {
        var latestDraft = draft.value
        showComposer(currentDraftText = { latestDraft }, onEdit = { latestDraft = it })
        focusComposer()
        compose.runOnIdle {
            val field = editor()!!
            val input = field.onCreateInputConnection(EditorInfo())!!
            input.setSelection(2, 2)
            input.setComposingText(",", 1)
            offline.value = true
        }
        compose.runOnIdle {
            val field = editor()!!
            assertTrue(field.hasFocus())
            assertEquals("PC, draft", field.text.toString())
            assertEquals(2, BaseInputConnection.getComposingSpanStart(field.text))
            assertEquals(3, field.selectionStart)
            field.onCreateInputConnection(EditorInfo())!!.commitText(".", 1)
            draft.value = latestDraft
            offline.value = false
        }
        compose.runOnIdle {
            assertEquals("PC. draft", editor()!!.text.toString())
            assertEquals(3, editor()!!.selectionStart)
            assertTrue(editor()!!.hasFocus())
        }
    }

    private fun showComposer(
        acceptEdits: Boolean = true,
        currentDraftText: (() -> String?)? = null,
        onEdit: ((String) -> Unit)? = null,
    ) = compose.setContent {
        GlowkinTheme {
            Surface {
                PiChatDetail(messages.value, null, draft.value, canEdit.value, null, false, { _, text ->
                    changes += text
                    if (onEdit != null) onEdit(text) else if (acceptEdits) draft.value = text
                }, Modifier, syncingDraft = syncing.value, draftOffline = offline.value,
                    currentDraftText = currentDraftText)
            }
        }
    }

    private fun focusComposer() = compose.runOnIdle { assertTrue(editor()!!.requestFocus()) }

    private fun editor(): EditText? = findEditor(compose.activity.window.decorView)

    private fun findEditor(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findEditor(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
