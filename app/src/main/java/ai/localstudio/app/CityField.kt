package ai.localstudio.app

import android.widget.AutoCompleteTextView

/**
 * A city search field: the list of thousands of cities must not open whole when the field is tapped
 * (it filled the screen above the keyboard and hid the field itself). Tapping selects the text so
 * typing replaces it, and the suggestions stay a short list under the field.
 */
fun AutoCompleteTextView.asCityField() {
    threshold = 1
    dropDownHeight = (240 * resources.displayMetrics.density).toInt()
    setSelectAllOnFocus(true)
    // The exposed-dropdown style opens the full list on a tap; only typed letters should.
    setOnClickListener { selectAll() }
    setOnFocusChangeListener { _, has -> if (has) post { dismissDropDown(); selectAll() } }
}
