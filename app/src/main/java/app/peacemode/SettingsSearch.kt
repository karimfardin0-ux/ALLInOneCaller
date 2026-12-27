package app.peacemode

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

internal fun filterSettings(content: LinearLayout, query: String): Boolean {
    val terms = query.lowercase(Locale.ROOT).split(SETTING_WORDS).filter(String::isNotBlank)
    var heading: TextView? = null
    var sectionMatches = false
    var found = false
    for (index in 0 until content.childCount) {
        val item = content.getChildAt(index)
        if (item is TextView && item.isAccessibilityHeading) {
            heading?.visibility = if (sectionMatches) View.VISIBLE else View.GONE
            heading = item
            sectionMatches = false
            continue
        }
        val matches = terms.isEmpty() || (item is TextView || item is ViewGroup) && settingMatches(
            buildString {
                append(heading?.text ?: "")
                appendSettingText(item)
            }, terms
        )
        item.visibility = if (matches) View.VISIBLE else View.GONE
        sectionMatches = sectionMatches || matches
        found = found || matches
    }
    heading?.visibility = if (sectionMatches) View.VISIBLE else View.GONE
    return found
}

private val SETTING_WORDS = Regex("[^\\p{L}\\p{N}]+")

internal fun settingMatches(text: String, terms: List<String>): Boolean {
    val searchable = text.lowercase(Locale.ROOT).replace(SETTING_WORDS, " ")
    return terms.all { it in searchable }
}

private fun StringBuilder.appendSettingText(view: View) {
    if (view is TextView) append(' ').append(view.text)
    view.contentDescription?.let { append(' ').append(it) }
    (view.tag as? String)?.let { append(' ').append(it) }
    if (view is ViewGroup) {
        for (index in 0 until view.childCount) {
            val child = view.getChildAt(index)
            if (child.visibility == View.VISIBLE) appendSettingText(child)
        }
    }
}
