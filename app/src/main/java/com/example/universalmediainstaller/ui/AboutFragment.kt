package com.example.universalmediainstaller.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BulletSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.example.universalmediainstaller.BuildConfig
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.databinding.FragmentAboutBinding
import com.google.android.material.snackbar.Snackbar

/** Whose idea the app is, everything it does and what it is built with. */
class AboutFragment : Fragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val b = FragmentAboutBinding.inflate(inflater, container, false)
        b.aboutText.text = getString(R.string.about, getString(R.string.app_name), BuildConfig.VERSION_NAME)
        b.aboutFeatures.text = bullets(R.array.about_features)
        b.aboutTech.text = bullets(R.array.about_tech)
        b.btnAuthorPage.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.about_page_url))))
            } catch (_: ActivityNotFoundException) {
                Snackbar.make(b.root, R.string.about_no_browser, Snackbar.LENGTH_LONG).show()
            }
        }
        return b.root
    }

    /** A list with bullets; items that start with # are headings. */
    private fun bullets(array: Int): CharSequence {
        val dp = resources.displayMetrics.density
        val out = SpannableStringBuilder()
        for (item in resources.getStringArray(array)) {
            if (out.isNotEmpty()) out.append('\n')
            val start = out.length
            val heading = item.startsWith('#')
            if (heading && start > 0) out.append('\n')
            out.append(item.removePrefix("#"))
            val span: Any = if (heading) StyleSpan(Typeface.BOLD) else BulletSpan((10 * dp).toInt())
            out.setSpan(span, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return out
    }
}
