package ru.example.meetingrecorder

import android.content.Context
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView

internal class PassageAdapter(context: Context, rows: List<Passage>, private val needle: String) :
    ArrayAdapter<Passage>(context, android.R.layout.simple_list_item_1, rows) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val textView = convertView as? TextView ?: TextView(context).apply {
            val pad = (resources.displayMetrics.density * 12).toInt()
            setPadding(2 * pad, pad, 2 * pad, pad)
            setTextColor(context.getColor(R.color.ivory))
            textSize = 16f
        }
        val item = getItem(position)!!
        val stamp = RecordingRepository.formatDuration(item.ms / 1000)
        val value = SpannableString("$stamp\n${item.text}")
        fun highlight(start: Int, end: Int) = value.setSpan(ForegroundColorSpan(context.getColor(R.color.brass)),
            start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        highlight(0, stamp.length)
        if (needle.isNotBlank()) {
            var next = stamp.length + 1
            while (true) {
                val match = value.indexOf(needle, next, ignoreCase = true)
                if (match < 0) break
                next = match + needle.length
                highlight(match, next)
            }
        }
        textView.text = value
        return textView
    }
}
