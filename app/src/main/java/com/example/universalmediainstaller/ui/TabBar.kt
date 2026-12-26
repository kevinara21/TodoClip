package com.example.universalmediainstaller.ui

import android.content.Context
import android.util.AttributeSet
import com.google.android.material.bottomnavigation.BottomNavigationView

/** The bottom bar with room for six tabs; the library stops at five. */
class TabBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : BottomNavigationView(context, attrs) {
    override fun getMaxItemCount() = 6
}
