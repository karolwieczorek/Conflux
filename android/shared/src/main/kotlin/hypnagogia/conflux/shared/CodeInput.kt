package hypnagogia.conflux.shared

import android.text.Editable
import android.text.Selection
import android.text.TextWatcher
import android.widget.EditText

/**
 * Makes a text field a field for a pairing code: what is typed into it is
 * shown as the receiver shows a code, in capital letters and groups of four,
 * and the field takes no more characters than a code has. The dash appears
 * as soon as a group is full, and deleting it takes the character before it
 * along, so that one press of the delete key always removes one character.
 */
object CodeInput {

    fun attach(field: EditText) {
        field.addTextChangedListener(
            object : TextWatcher {
                /** True while this watcher itself changes the text. */
                private var formatting = false

                /** Where a dash is being deleted, and the text it is deleted from. Negative when none is. */
                private var dashAt = -1
                private var before = ""

                override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) {
                    if (formatting) return
                    dashAt = if (count == 1 && after == 0 && text[start] == '-') start else -1
                    if (dashAt >= 0) before = text.toString()
                }

                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit

                override fun afterTextChanged(text: Editable) {
                    if (formatting) return
                    val typed = text.toString()
                    val cursor = Selection.getSelectionEnd(text).coerceIn(0, typed.length)
                    val shown: String
                    // How many characters of the code are in front of the cursor.
                    val charactersBefore: Int
                    if (dashAt >= 0) {
                        shown = Pairing.deleteDash(before, dashAt)
                        charactersBefore = (Pairing.count(before.substring(0, dashAt)) - 1).coerceAtLeast(0)
                    } else {
                        shown = Pairing.format(typed)
                        charactersBefore = Pairing.count(typed.substring(0, cursor))
                    }
                    dashAt = -1
                    if (shown == typed) return
                    formatting = true
                    text.replace(0, text.length, shown)
                    Selection.setSelection(text, Pairing.positionAfter(shown, charactersBefore))
                    formatting = false
                }
            },
        )
    }
}
