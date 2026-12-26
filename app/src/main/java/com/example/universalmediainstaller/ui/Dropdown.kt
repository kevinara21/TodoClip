package com.example.universalmediainstaller.ui

import android.widget.ArrayAdapter
import android.widget.Filter
import com.example.universalmediainstaller.R
import com.google.android.material.textfield.MaterialAutoCompleteTextView

/**
 * The options of a dropdown menu. The usual adapter filters them by the text in the field, so when
 * Android restored that text (after changing the theme, for instance) only the chosen one was left.
 */
fun MaterialAutoCompleteTextView.setOptions(items: List<String>) = setAdapter(
    object : ArrayAdapter<String>(context, R.layout.item_dropdown, items) {
        private val everything = object : Filter() {
            override fun performFiltering(text: CharSequence?) = FilterResults().apply { values = items; count = items.size }
            override fun publishResults(text: CharSequence?, results: FilterResults?) = notifyDataSetChanged()
        }
        override fun getFilter() = everything
    }
)
