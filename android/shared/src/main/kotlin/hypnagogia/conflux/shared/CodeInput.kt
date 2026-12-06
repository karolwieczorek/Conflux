package hypnagogia.conflux.shared

import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText

/**
 * Makes a text field a field for a pairing code: what is typed into it is
 * shown as the receiver shows a code, in capital letters and groups of four,
 * and the field takes no more characters than a code has.
 */
object CodeInput {

    fun attach(field: EditText) {
        field.addTextChangedListener(
            object : TextWatcher {
                /** True while this watcher itself changes the text. */
                private var formatting = false

                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit

                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit

                override fun afterTextChanged(text: Editable) {
                    if (formatting) return
                    val typed = text.toString()
                    val shown = Pairing.format(typed)
                    if (shown == typed) return
                    formatting = true
                    text.replace(0, text.length, shown)
                    formatting = false
                }
            },
        )
    }
}
