package com.example.universalmediainstaller.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.AppSettings
import com.example.universalmediainstaller.core.CookieStore
import com.example.universalmediainstaller.download.DownloadService
import com.example.universalmediainstaller.core.Engine
import com.example.universalmediainstaller.databinding.FragmentSettingsBinding
import com.example.universalmediainstaller.download.MediaStorage
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val b get() = _binding!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()

        val themeValues = listOf(AppSettings.THEME_SYSTEM, AppSettings.THEME_LIGHT, AppSettings.THEME_DARK)
        val themeLabels = listOf(R.string.theme_system, R.string.theme_light, R.string.theme_dark).map { getString(it) }
        b.themeDropdown.setOptions(themeLabels)
        b.themeDropdown.setText(themeLabels[themeValues.indexOf(AppSettings.theme(ctx)).coerceAtLeast(0)], false)
        b.themeDropdown.setOnItemClickListener { _, _, position, _ ->
            val value = themeValues[position]
            if (value != AppSettings.theme(ctx)) AppSettings.setTheme(ctx, value)
        }

        b.swDynamic.isEnabled = DynamicColors.isDynamicColorAvailable()
        b.swDynamic.isChecked = AppSettings.dynamicColors(ctx)
        b.swDynamic.setOnCheckedChangeListener { _, checked ->
            if (checked == AppSettings.dynamicColors(ctx)) return@setOnCheckedChangeListener
            AppSettings.setDynamicColors(ctx, checked)
            activity?.recreate()
        }

        b.swClipboard.isChecked = AppSettings.clipboardDetection(ctx)
        b.swClipboard.setOnCheckedChangeListener { _, checked -> AppSettings.setClipboardDetection(ctx, checked) }

        b.swAutoUpdate.isChecked = AppSettings.autoUpdateEngine(ctx)
        b.swAutoUpdate.setOnCheckedChangeListener { _, checked -> AppSettings.setAutoUpdateEngine(ctx, checked) }

        b.swQuickShare.isChecked = AppSettings.quickShare(ctx)
        b.swQuickShare.setOnCheckedChangeListener { _, checked -> AppSettings.setQuickShare(ctx, checked) }
        b.swWifiOnly.isChecked = AppSettings.wifiOnly(ctx)
        b.swWifiOnly.setOnCheckedChangeListener { _, checked ->
            AppSettings.setWifiOnly(ctx, checked)
            if (!checked) DownloadService.processQueue(ctx)
        }
        b.swOrganize.isChecked = AppSettings.organizeFolders(ctx)
        b.swOrganize.setOnCheckedChangeListener { _, checked -> AppSettings.setOrganizeFolders(ctx, checked) }
        b.parallelSlider.value = AppSettings.maxParallel(ctx).toFloat()
        b.parallelValue.text = AppSettings.maxParallel(ctx).toString()
        b.parallelSlider.addOnChangeListener { _, value, fromUser ->
            b.parallelValue.text = value.toInt().toString()
            if (fromUser) {
                AppSettings.setMaxParallel(ctx, value.toInt())
                // Start extra workers right away if downloads are waiting.
                if (com.example.universalmediainstaller.core.DownloadRepository.hasQueued()) DownloadService.processQueue(ctx)
            }
        }

        b.saveLocation.text = getString(R.string.save_location, MediaStorage.FOLDER)
        b.btnUpdate.setOnClickListener { updateEngine() }
        b.btnLog.setOnClickListener { showLog() }
        refreshVersion()
    }

    override fun onResume() {
        super.onResume()
        renderAccounts()
    }

    /** One row per site: signed in or not, with a button to sign in / out. */
    private fun renderAccounts() {
        val binding = _binding ?: return
        val ctx = requireContext()
        binding.accountsList.removeAllViews()
        for (site in CookieStore.Site.values()) {
            val row = layoutInflater.inflate(R.layout.item_account, binding.accountsList, false)
            val logged = CookieStore.isLoggedIn(ctx, site)
            row.findViewById<TextView>(R.id.accountName).text = site.label
            row.findViewById<TextView>(R.id.accountState).setText(if (logged) R.string.account_logged_in else R.string.account_logged_out)
            row.findViewById<com.google.android.material.button.MaterialButton>(R.id.accountButton).apply {
                setText(if (logged) R.string.logout else R.string.login)
                setOnClickListener {
                    if (logged) {
                        CookieStore.logout(ctx, site)
                        renderAccounts()
                    } else {
                        startActivity(LoginActivity.intent(ctx, site))
                    }
                }
            }
            binding.accountsList.addView(row)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun refreshVersion() {
        viewLifecycleOwner.lifecycleScope.launch {
            val version = withContext(Dispatchers.IO) {
                runCatching {
                    Engine.ensureInit(requireContext().applicationContext)
                    Engine.version(requireContext().applicationContext)
                }.getOrDefault("—")
            }
            _binding?.engineVersion?.text = getString(R.string.engine_version, version)
        }
    }

    private fun updateEngine() {
        b.btnUpdate.isEnabled = false
        b.btnUpdate.setText(R.string.updating)
        viewLifecycleOwner.lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                try {
                    Engine.update(requireContext().applicationContext)
                } catch (e: Exception) {
                    "No se pudo actualizar: ${e.message?.lineSequence()?.firstOrNull() ?: "sin conexión a internet"}"
                }
            }
            AppLog.log(AppLog.Level.INFO, message)
            val binding = _binding ?: return@launch
            binding.btnUpdate.isEnabled = true
            binding.btnUpdate.setText(R.string.update_now)
            Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
            refreshVersion()
        }
    }

    private fun showLog() {
        val lines = AppLog.lines.value
        val text = TextView(requireContext()).apply {
            text = if (lines.isEmpty()) getString(R.string.log_empty) else lines.joinToString("\n")
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val scroll = androidx.core.widget.NestedScrollView(requireContext()).apply { addView(text) }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.view_log)
            .setView(scroll)
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.clear) { _, _ -> AppLog.clear() }
            .show()
    }
}
