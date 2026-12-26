package com.example.universalmediainstaller

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.universalmediainstaller.convert.ConvertInputBus
import com.example.universalmediainstaller.core.DownloadRepository
import com.example.universalmediainstaller.core.SharedLinkBus
import com.example.universalmediainstaller.databinding.ActivityMainBinding
import com.example.universalmediainstaller.editor.EditorFragment
import com.example.universalmediainstaller.ui.AboutFragment
import com.example.universalmediainstaller.ui.ConvertFragment
import com.example.universalmediainstaller.ui.DownloadFragment
import com.example.universalmediainstaller.ui.LibraryFragment
import com.example.universalmediainstaller.ui.SettingsFragment
import com.example.universalmediainstaller.util.PlatformDetector
import kotlinx.coroutines.launch

/** Hosts the tabs: Download, Convert, Editor, Library, About and Settings. */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val legacyStoragePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private companion object {
        const val KEY_TAB = "current_tab"
        const val ACTION_CONVERT = "umd.action.CONVERT"
        const val ACTION_LIBRARY = "umd.action.LIBRARY"
    }

    private var currentTab = R.id.nav_download

    private val tabs = linkedMapOf(
        R.id.nav_download to "download",
        R.id.nav_convert to "convert",
        R.id.nav_editor to "editor",
        R.id.nav_library to "library",
        R.id.nav_about to "about",
        R.id.nav_settings to "settings"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.fragmentContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right)
            insets
        }

        setupTabs(savedInstanceState)
        requestPermissionsIfNeeded()
        observeActiveDownloads()
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android 10+ only lets the focused app read the clipboard.
        if (hasFocus) currentFragment<DownloadFragment>()?.checkClipboardForLink()
    }

    private fun setupTabs(savedInstanceState: Bundle?) {
        val fm = supportFragmentManager
        if (savedInstanceState == null) {
            fm.beginTransaction()
                .add(R.id.fragmentContainer, DownloadFragment(), tabs[R.id.nav_download])
                .add(R.id.fragmentContainer, ConvertFragment(), tabs[R.id.nav_convert])
                .add(R.id.fragmentContainer, LibraryFragment(), tabs[R.id.nav_library])
                .add(R.id.fragmentContainer, SettingsFragment(), tabs[R.id.nav_settings])
                .commitNow()
        }
        // The bottom bar restores its own selection only after onCreate, so after a theme
        // change it would still say "Ajustes" while we showed "Descargar". Keep our own copy.
        currentTab = savedInstanceState?.getInt(KEY_TAB)?.takeIf { it in tabs } ?: R.id.nav_download
        binding.bottomNav.selectedItemId = currentTab
        showTab(currentTab)
        binding.bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }
        binding.bottomNav.setOnItemReselectedListener { }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        // Re-apply in case the restored bottom bar state differs from ours.
        if (binding.bottomNav.selectedItemId != currentTab) binding.bottomNav.selectedItemId = currentTab
    }

    private fun showTab(itemId: Int) {
        currentTab = itemId
        val fm = supportFragmentManager
        val tx = fm.beginTransaction().setReorderingAllowed(true)
        // The editor loads its project when it is opened for the first time.
        if (itemId == R.id.nav_editor && fm.findFragmentByTag(tabs[itemId]) == null) {
            tx.add(R.id.fragmentContainer, EditorFragment(), tabs[itemId])
        }
        if (itemId == R.id.nav_about && fm.findFragmentByTag(tabs[itemId]) == null) {
            tx.add(R.id.fragmentContainer, AboutFragment(), tabs[itemId])
        }
        for ((id, tag) in tabs) {
            val f = fm.findFragmentByTag(tag) ?: continue
            if (id == itemId) tx.show(f) else tx.hide(f)
        }
        tx.commit()
    }

    fun selectTab(itemId: Int) {
        binding.bottomNav.selectedItemId = itemId
    }

    private inline fun <reified T : Fragment> currentFragment(): T? =
        supportFragmentManager.fragments.filterIsInstance<T>().firstOrNull()?.takeIf { it.isVisible }

    /** Shows a badge with the number of running/queued downloads on the Download tab. */
    private fun observeActiveDownloads() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadRepository.items.collect { items ->
                    val pending = items.count { it.status.isActive || it.status == com.example.universalmediainstaller.model.DownloadStatus.QUEUED }
                    if (pending > 0) {
                        binding.bottomNav.getOrCreateBadge(R.id.nav_download).number = pending
                    } else {
                        binding.bottomNav.removeBadge(R.id.nav_download)
                    }
                }
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_CONVERT -> {
                selectTab(R.id.nav_convert)
                ConvertInputBus.openPicker.value = true
                intent.action = Intent.ACTION_MAIN
                return
            }
            ACTION_LIBRARY -> {
                selectTab(R.id.nav_library)
                intent.action = Intent.ACTION_MAIN
                return
            }
        }
        if (intent?.action != Intent.ACTION_SEND) return
        val url = PlatformDetector.extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT)) ?: return
        SharedLinkBus.pending.value = url
        selectTab(R.id.nav_download)
        // Consume it so a rotation does not re-share the same link.
        intent.action = Intent.ACTION_MAIN
    }

    private fun requestPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            legacyStoragePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }
}
