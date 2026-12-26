package com.example.universalmediainstaller.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.CookieStore
import com.example.universalmediainstaller.databinding.ActivityLoginBinding

/**
 * Opens a site's own sign-in page. The user signs in there themselves; when they tap
 * "Listo" the session cookies are saved so yt-dlp can download private or restricted posts.
 */
class LoginActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_SITE = "site"
        fun intent(c: Context, site: CookieStore.Site) =
            Intent(c, LoginActivity::class.java).putExtra(EXTRA_SITE, site.name)
    }

    private lateinit var b: ActivityLoginBinding
    private lateinit var site: CookieStore.Site

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        site = runCatching { CookieStore.Site.valueOf(intent.getStringExtra(EXTRA_SITE) ?: "") }.getOrNull()
            ?: run { finish(); return }
        enableEdgeToEdge()
        b = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(b.root)
        ViewCompat.setOnApplyWindowInsetsListener(b.loginRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }

        b.loginTitle.text = getString(R.string.login_title, site.label)
        b.btnLoginClose.setOnClickListener { finish() }
        b.btnLoginDone.setOnClickListener { saveAndClose() }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(b.loginWeb, true)
        b.loginWeb.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
        }
        b.loginWeb.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                b.loginProgress.isVisible = true
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                b.loginProgress.isVisible = false
            }
        }
        b.loginWeb.webChromeClient = WebChromeClient()
        if (savedInstanceState == null) b.loginWeb.loadUrl(site.loginUrl) else b.loginWeb.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        b.loginWeb.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (b.loginWeb.canGoBack()) b.loginWeb.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun saveAndClose() {
        val count = CookieStore.saveFromWebView(applicationContext, site)
        if (count == 0) {
            Toast.makeText(this, R.string.login_nothing, Toast.LENGTH_LONG).show()
            return
        }
        AppLog.log(AppLog.Level.OK, "Sesión guardada para ${site.label}")
        Toast.makeText(this, getString(R.string.login_saved, site.label), Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onDestroy() {
        if (::b.isInitialized) b.loginWeb.destroy()
        super.onDestroy()
    }
}
