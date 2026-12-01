package com.tanmaydatta.zerovoice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.color.DynamicColors
import com.tanmaydatta.zerovoice.databinding.ActivityMainBinding
import com.tanmaydatta.zerovoice.engine.DictationMode
import com.tanmaydatta.zerovoice.engine.ModelStatus
import com.tanmaydatta.zerovoice.engine.WhistleEngine
import com.tanmaydatta.zerovoice.engine.WhistleLanguage
import com.tanmaydatta.zerovoice.engine.ZeroVoicePrefs
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: ZeroVoicePrefs
    private var micPermissionRequestedBefore = false

    private val requestMicPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        micPermissionRequestedBefore = true
        refreshSetupChecklist()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = ZeroVoicePrefs(this)

        applyEdgeToEdgeInsets()
        setupChecklistActions()
        setupPreferencesControls()
        setupSandboxControls()
        verifyOfflineModel()
    }

    override fun onResume() {
        super.onResume()
        refreshSetupChecklist()
        syncPreferencesUi()
    }

    private fun applyEdgeToEdgeInsets() {
        val baseTop = binding.mainContentContainer.paddingTop
        val baseBottom = binding.mainContentContainer.paddingBottom
        val baseStart = binding.mainContentContainer.paddingStart
        val baseEnd = binding.mainContentContainer.paddingEnd

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainScrollView) { _, insets ->
            val barsAndIme = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime(),
            )
            binding.mainContentContainer.updatePadding(
                left = baseStart + barsAndIme.left,
                top = baseTop + barsAndIme.top,
                right = baseEnd + barsAndIme.right,
                bottom = baseBottom + barsAndIme.bottom,
            )
            insets
        }
    }

    private fun setupChecklistActions() {
        binding.btnGrantMic.setOnClickListener {
            if (hasMicPermission()) return@setOnClickListener
            val shouldExplain = shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            if (micPermissionRequestedBefore && !shouldExplain) {
                openAppSettings()
            } else {
                requestMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        binding.btnEnableIme.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        binding.btnSelectIme.setOnClickListener {
            showInputMethodPicker()
        }
    }

    private fun setupPreferencesControls() {
        val chipGroup = binding.mainLanguageChipGroup
        chipGroup.removeAllViews()
        WhistleLanguage.entries.forEach { language ->
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = getString(language.labelRes)
                isCheckable = true
                isClickable = true
                tag = language
                setOnClickListener {
                    prefs.selectedLanguage = language
                }
            }
            chipGroup.addView(chip)
        }

        binding.toggleDictationMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.dictationMode = when (checkedId) {
                R.id.btnModeHold -> DictationMode.HOLD_TO_SPEAK
                else -> DictationMode.TAP_TO_SPEAK
            }
        }

        syncPreferencesUi()
    }

    private fun setupSandboxControls() {
        binding.btnSandboxSwitchIme.setOnClickListener {
            binding.etSandbox.requestFocus()
            showInputMethodPicker()
        }

        binding.btnSandboxClear.setOnClickListener {
            binding.etSandbox.text?.clear()
        }
    }

    private fun syncPreferencesUi() {
        val selectedLang = prefs.selectedLanguage
        val chipGroup = binding.mainLanguageChipGroup
        for (i in 0 until chipGroup.childCount) {
            val chip = chipGroup.getChildAt(i) as? Chip ?: continue
            chip.isChecked = (chip.tag == selectedLang)
        }

        val targetModeBtnId = when (prefs.dictationMode) {
            DictationMode.TAP_TO_SPEAK -> R.id.btnModeTap
            DictationMode.HOLD_TO_SPEAK -> R.id.btnModeHold
        }
        if (binding.toggleDictationMode.checkedButtonId != targetModeBtnId) {
            binding.toggleDictationMode.check(targetModeBtnId)
        }
    }

    private fun refreshSetupChecklist() {
        val micGranted = hasMicPermission()
        val imeEnabled = isZeroVoiceImeEnabled()
        val greenTint = ContextCompat.getColor(this, R.color.zv_tertiary)
        val primaryTint = ContextCompat.getColor(this, R.color.zv_primary)

        if (micGranted) {
            binding.ivMicStatus.setImageResource(R.drawable.ic_check_circle)
            binding.ivMicStatus.setColorFilter(greenTint)
            binding.tvMicDesc.setText(R.string.step_mic_desc_granted)
            binding.btnGrantMic.setText(R.string.status_done)
            binding.btnGrantMic.isEnabled = false
        } else {
            binding.ivMicStatus.setImageResource(R.drawable.ic_mic)
            binding.ivMicStatus.setColorFilter(primaryTint)
            binding.tvMicDesc.setText(R.string.step_mic_desc_needed)
            val permanentlyDenied = micPermissionRequestedBefore &&
                !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            binding.btnGrantMic.setText(
                if (permanentlyDenied) R.string.action_open_app_settings else R.string.action_grant_mic,
            )
            binding.btnGrantMic.isEnabled = true
        }

        if (imeEnabled) {
            binding.ivImeStatus.setImageResource(R.drawable.ic_check_circle)
            binding.ivImeStatus.setColorFilter(greenTint)
            binding.tvImeDesc.setText(R.string.step_ime_desc_enabled)
            binding.btnEnableIme.setText(R.string.status_done)
            binding.btnEnableIme.isEnabled = false
            binding.btnSelectIme.isEnabled = true
        } else {
            binding.ivImeStatus.setImageResource(R.drawable.ic_keyboard_switch)
            binding.ivImeStatus.setColorFilter(primaryTint)
            binding.tvImeDesc.setText(R.string.step_ime_desc_needed)
            binding.btnEnableIme.setText(R.string.action_enable_ime)
            binding.btnEnableIme.isEnabled = true
            binding.btnSelectIme.isEnabled = false
        }
    }

    private fun verifyOfflineModel() {
        binding.tvModelStatus.setText(R.string.model_status_checking)
        val needleLinked = WhistleEngine.shared.isNeedleCompiledIn()
        binding.tvEngineStatus.setText(
            if (needleLinked) R.string.engine_linked_yes else R.string.engine_linked_no,
        )

        lifecycleScope.launch {
            when (val status = WhistleEngine.shared.ensureInitialized(this@MainActivity)) {
                is ModelStatus.Ready -> {
                    binding.ivModelStatus.setImageResource(R.drawable.ic_shield_offline)
                    binding.ivModelStatus.setColorFilter(
                        ContextCompat.getColor(this@MainActivity, R.color.zv_tertiary),
                    )
                    binding.tvModelStatus.text = getString(
                        R.string.model_status_ready,
                        status.formattedSize,
                    )
                }
                is ModelStatus.MissingAsset -> {
                    binding.ivModelStatus.setImageResource(R.drawable.ic_shield_offline)
                    binding.ivModelStatus.setColorFilter(
                        ContextCompat.getColor(this@MainActivity, R.color.zv_warning),
                    )
                    binding.tvModelStatus.setText(R.string.model_status_missing_asset)
                }
                is ModelStatus.Error -> {
                    binding.ivModelStatus.setImageResource(R.drawable.ic_shield_offline)
                    binding.ivModelStatus.setColorFilter(
                        ContextCompat.getColor(this@MainActivity, R.color.zv_recording),
                    )
                    binding.tvModelStatus.text = getString(
                        R.string.model_status_error,
                        status.reason,
                    )
                }
            }
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun isZeroVoiceImeEnabled(): Boolean {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
        return imm.enabledInputMethodList.any { it.packageName == packageName }
    }

    private fun showInputMethodPicker() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.showInputMethodPicker()
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        startActivity(intent)
    }
}
