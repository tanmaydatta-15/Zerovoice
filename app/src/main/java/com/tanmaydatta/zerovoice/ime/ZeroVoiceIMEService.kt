package com.tanmaydatta.zerovoice.ime

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import com.google.android.material.chip.Chip
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.tanmaydatta.zerovoice.MainActivity
import com.tanmaydatta.zerovoice.R
import com.tanmaydatta.zerovoice.audio.AudioRecorderManager
import com.tanmaydatta.zerovoice.databinding.ImeZeroVoiceBinding
import com.tanmaydatta.zerovoice.engine.DictationMode
import com.tanmaydatta.zerovoice.engine.ModelStatus
import com.tanmaydatta.zerovoice.engine.TranscriptionResult
import com.tanmaydatta.zerovoice.engine.WhistleEngine
import com.tanmaydatta.zerovoice.engine.WhistleLanguage
import com.tanmaydatta.zerovoice.engine.ZeroVoicePrefs
import com.tanmaydatta.zerovoice.ui.VoicePulseView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class ZeroVoiceIMEService : InputMethodService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefs: ZeroVoicePrefs
    private lateinit var recorder: AudioRecorderManager

    private var binding: ImeZeroVoiceBinding? = null
    private var selectedLanguage: WhistleLanguage = WhistleLanguage.ENGLISH
    private var dictationMode: DictationMode = DictationMode.TAP_TO_SPEAK

    private var isTranscribing: Boolean = false
    private var lastCommittedLength: Int = 0
    private var backspaceRepeatJob: Job? = null
    private var statusResetJob: Job? = null
    private var statusRequiresSetupAction: Boolean = false

    override fun onCreate() {
        super.onCreate()
        prefs = ZeroVoicePrefs(this)
        recorder = AudioRecorderManager(this, serviceScope)
        selectedLanguage = prefs.selectedLanguage
        dictationMode = prefs.dictationMode

        // Pre-warm Whistle model asynchronously so first dictation is instantaneous
        serviceScope.launch {
            WhistleEngine.shared.ensureInitialized(this@ZeroVoiceIMEService)
        }
    }

    override fun onCreateInputView(): View {
        val themedContext = DynamicColors.wrapContextIfAvailable(
            ContextThemeWrapper(this, R.style.Theme_ZeroVoice_IME),
        )
        val viewBinding = ImeZeroVoiceBinding.inflate(LayoutInflater.from(themedContext))
        binding = viewBinding

        setupLanguageChips(viewBinding, themedContext)
        setupControls(viewBinding)
        observeRecorderStreams()
        refreshAllUi()
        return viewBinding.root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        selectedLanguage = prefs.selectedLanguage
        dictationMode = prefs.dictationMode
        lastCommittedLength = 0
        refreshAllUi()
        checkPrerequisitesAndPreload()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopOngoingInteractions()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        stopOngoingInteractions()
        super.onWindowHidden()
    }

    override fun onDestroy() {
        stopOngoingInteractions()
        serviceScope.cancel()
        binding = null
        super.onDestroy()
    }

    private fun setupLanguageChips(viewBinding: ImeZeroVoiceBinding, themedContext: android.content.Context) {
        val chipGroup = viewBinding.imeLanguageChipGroup
        chipGroup.removeAllViews()
        WhistleLanguage.entries.forEach { language ->
            val chip = Chip(themedContext).apply {
                id = View.generateViewId()
                text = getString(language.labelRes)
                isCheckable = true
                isClickable = true
                isChecked = (language == selectedLanguage)
                tag = language
                setOnClickListener {
                    selectLanguage(language)
                    viewBinding.languagePickerScroll.visibility = View.GONE
                }
            }
            chipGroup.addView(chip)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls(viewBinding: ImeZeroVoiceBinding) {
        // Language selector pill toggles inline 7-language chip bar
        viewBinding.btnLanguage.setOnClickListener { view ->
            performKeyHaptic(view)
            val isVisible = viewBinding.languagePickerScroll.visibility == View.VISIBLE
            viewBinding.languagePickerScroll.visibility = if (isVisible) View.GONE else View.VISIBLE
            syncLanguageChipSelection()
        }

        // Dictation mode pill toggles Tap-to-Speak <-> Hold-to-Speak
        viewBinding.btnModeToggle.setOnClickListener { view ->
            performKeyHaptic(view)
            if (recorder.isRecording) {
                recorder.stopRecording()
            }
            dictationMode = dictationMode.toggled()
            prefs.dictationMode = dictationMode
            refreshModeUi()
            if (!isTranscribing) {
                setIdleStatus()
            }
        }

        // Status text doubles as quick-fix shortcut when mic permission or model setup is needed
        viewBinding.tvStatus.setOnClickListener {
            if (statusRequiresSetupAction) {
                openCompanionApp()
            }
        }

        // Large central Microphone button supporting both Tap-to-Speak and Hold-to-Speak
        viewBinding.btnMic.setOnTouchListener { view, event ->
            if (dictationMode == DictationMode.HOLD_TO_SPEAK) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        view.isPressed = true
                        performKeyHaptic(view)
                        beginDictation(autoStopOnSilence = false)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.isPressed = false
                        if (recorder.isRecording) {
                            performKeyHaptic(view)
                            recorder.stopRecording()
                        }
                        true
                    }
                    else -> false
                }
            } else {
                false
            }
        }

        viewBinding.btnMic.setOnClickListener { view ->
            if (dictationMode == DictationMode.TAP_TO_SPEAK) {
                performKeyHaptic(view)
                if (recorder.isRecording) {
                    recorder.stopRecording()
                } else {
                    beginDictation(autoStopOnSilence = true)
                }
            }
        }

        // Switch Keyboard button -> returns cleanly to previous keyboard
        viewBinding.btnSwitchKeyboard.setOnClickListener { view ->
            performKeyHaptic(view)
            switchBackToPreviousKeyboard()
        }

        // Backspace key with press-and-hold repeat deletion
        viewBinding.btnBackspace.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    performKeyHaptic(view)
                    deleteSingleChar()
                    startBackspaceRepeat()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    stopBackspaceRepeat()
                    true
                }
                else -> false
            }
        }

        // Space bar
        viewBinding.btnSpace.setOnClickListener { view ->
            performKeyHaptic(view)
            currentInputConnection?.commitText(" ", 1)
            lastCommittedLength = 0
            updateUndoEnabled()
        }

        // Undo last dictated phrase
        viewBinding.btnUndo.setOnClickListener { view ->
            performKeyHaptic(view)
            if (lastCommittedLength > 0) {
                currentInputConnection?.deleteSurroundingText(lastCommittedLength, 0)
                lastCommittedLength = 0
                updateUndoEnabled()
            }
        }

        // Newline / Send key
        viewBinding.btnEnter.setOnClickListener { view ->
            performKeyHaptic(view)
            performEnterOrSendAction()
        }
    }

    private fun observeRecorderStreams() {
        serviceScope.launch {
            recorder.amplitude.collectLatest { level ->
                binding?.voicePulseView?.updateAmplitude(level)
            }
        }
        serviceScope.launch {
            recorder.elapsedMs.collectLatest { ms ->
                if (recorder.isRecording) {
                    binding?.tvStatus?.text = getString(
                        R.string.ime_status_listening,
                        formatDuration(ms),
                    )
                }
            }
        }
    }

    private fun checkPrerequisitesAndPreload() {
        if (!recorder.hasRecordPermission()) {
            showActionableStatus(getString(R.string.ime_status_mic_permission))
            return
        }
        serviceScope.launch {
            when (WhistleEngine.shared.ensureInitialized(this@ZeroVoiceIMEService)) {
                is ModelStatus.Ready -> {
                    if (!WhistleEngine.shared.isNeedleCompiledIn()) {
                        showActionableStatus(getString(R.string.ime_status_engine_pending))
                    } else if (!recorder.isRecording && !isTranscribing) {
                        setIdleStatus()
                    }
                }
                is ModelStatus.MissingAsset -> {
                    showActionableStatus(getString(R.string.ime_status_model_missing))
                }
                is ModelStatus.Error -> {
                    showActionableStatus(getString(R.string.ime_status_model_missing))
                }
            }
        }
    }

    private fun beginDictation(autoStopOnSilence: Boolean) {
        if (isTranscribing) return

        if (!recorder.hasRecordPermission()) {
            showActionableStatus(getString(R.string.ime_status_mic_permission))
            openCompanionApp()
            return
        }

        statusResetJob?.cancel()
        statusRequiresSetupAction = false

        val started = recorder.startRecording(
            autoStopOnSilence = autoStopOnSilence,
            onChunkReady = { pcmData, isFinalChunk ->
                handleRecordedChunk(pcmData, isFinalChunk)
            },
            onError = { errorMsg ->
                updateMicVisualState(recording = false, transcribing = false)
                showTransientStatus(errorMsg)
            },
        )

        if (started) {
            updateMicVisualState(recording = true, transcribing = false)
            binding?.tvStatus?.text = getString(R.string.ime_status_listening, "0:00")
        }
    }

    private fun handleRecordedChunk(pcmData: FloatArray, isFinalChunk: Boolean) {
        if (pcmData.isEmpty()) {
            if (isFinalChunk) {
                updateMicVisualState(recording = false, transcribing = false)
                showTransientStatus(getString(R.string.ime_status_no_speech))
            }
            return
        }

        if (isFinalChunk) {
            isTranscribing = true
            updateMicVisualState(recording = false, transcribing = true)
            binding?.tvStatus?.text = getString(R.string.ime_status_transcribing)
        } else {
            // 29-second automatic chunk boundary: transcribe seamlessly while keeping mic active
            binding?.tvStatus?.text = getString(R.string.ime_status_chunk_split)
        }

        val activeLang = selectedLanguage
        serviceScope.launch {
            val result = WhistleEngine.shared.transcribe(
                context = this@ZeroVoiceIMEService,
                pcmData = pcmData,
                language = activeLang,
            )

            if (isFinalChunk) {
                isTranscribing = false
                updateMicVisualState(recording = false, transcribing = false)
            }

            when (result) {
                is TranscriptionResult.Success -> {
                    val committed = "${result.text} "
                    currentInputConnection?.commitText(committed, 1)
                    lastCommittedLength = committed.length
                    updateUndoEnabled()
                    binding?.btnMic?.let { performKeyHaptic(it) }
                    if (isFinalChunk) {
                        showTransientStatus(getString(R.string.ime_status_inserted, result.elapsedMs))
                    }
                }
                TranscriptionResult.Empty -> {
                    if (isFinalChunk) {
                        showTransientStatus(getString(R.string.ime_status_no_speech))
                    }
                }
                TranscriptionResult.ModelMissing -> {
                    showActionableStatus(getString(R.string.ime_status_model_missing))
                }
                TranscriptionResult.EngineNotLinked -> {
                    showActionableStatus(getString(R.string.ime_status_engine_pending))
                }
                is TranscriptionResult.Error -> {
                    showTransientStatus(result.message)
                }
            }
        }
    }

    private fun selectLanguage(language: WhistleLanguage) {
        selectedLanguage = language
        prefs.selectedLanguage = language
        binding?.btnLanguage?.text = language.shortBadge
        syncLanguageChipSelection()
    }

    private fun syncLanguageChipSelection() {
        val chipGroup = binding?.imeLanguageChipGroup ?: return
        for (i in 0 until chipGroup.childCount) {
            val chip = chipGroup.getChildAt(i) as? Chip ?: continue
            chip.isChecked = (chip.tag == selectedLanguage)
        }
    }

    private fun refreshAllUi() {
        binding?.btnLanguage?.text = selectedLanguage.shortBadge
        syncLanguageChipSelection()
        refreshModeUi()
        updateUndoEnabled()
        updateMicVisualState(recording = recorder.isRecording, transcribing = isTranscribing)
        if (!recorder.isRecording && !isTranscribing && !statusRequiresSetupAction) {
            setIdleStatus()
        }
    }

    private fun refreshModeUi() {
        val viewBinding = binding ?: return
        viewBinding.btnModeToggle.text = when (dictationMode) {
            DictationMode.TAP_TO_SPEAK -> getString(R.string.mode_tap_short)
            DictationMode.HOLD_TO_SPEAK -> getString(R.string.mode_hold_short)
        }
        viewBinding.btnMic.contentDescription = when (dictationMode) {
            DictationMode.TAP_TO_SPEAK -> if (recorder.isRecording) {
                getString(R.string.cd_mic_stop)
            } else {
                getString(R.string.cd_mic_start)
            }
            DictationMode.HOLD_TO_SPEAK -> getString(R.string.cd_mic_hold)
        }
    }

    private fun updateMicVisualState(recording: Boolean, transcribing: Boolean) {
        val viewBinding = binding ?: return
        val micButton = viewBinding.btnMic
        when {
            recording -> {
                viewBinding.voicePulseView.setVisualState(VoicePulseView.VisualState.LISTENING)
                micButton.setIconResource(R.drawable.ic_stop)
                micButton.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.zv_recording),
                )
                micButton.iconTint = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.zv_on_recording),
                )
                micButton.contentDescription = getString(R.string.cd_mic_stop)
            }
            transcribing -> {
                viewBinding.voicePulseView.setVisualState(VoicePulseView.VisualState.TRANSCRIBING)
                micButton.setIconResource(R.drawable.ic_mic)
                val secondaryColor = MaterialColors.getColor(
                    micButton,
                    com.google.android.material.R.attr.colorSecondary,
                    ContextCompat.getColor(this, R.color.zv_secondary),
                )
                val onSecondaryColor = MaterialColors.getColor(
                    micButton,
                    com.google.android.material.R.attr.colorOnSecondary,
                    ContextCompat.getColor(this, R.color.zv_on_secondary),
                )
                micButton.backgroundTintList = ColorStateList.valueOf(secondaryColor)
                micButton.iconTint = ColorStateList.valueOf(onSecondaryColor)
            }
            else -> {
                viewBinding.voicePulseView.setVisualState(VoicePulseView.VisualState.IDLE)
                micButton.setIconResource(R.drawable.ic_mic)
                val primaryColor = MaterialColors.getColor(
                    micButton,
                    com.google.android.material.R.attr.colorPrimary,
                    ContextCompat.getColor(this, R.color.zv_primary),
                )
                val onPrimaryColor = MaterialColors.getColor(
                    micButton,
                    com.google.android.material.R.attr.colorOnPrimary,
                    ContextCompat.getColor(this, R.color.zv_on_primary),
                )
                micButton.backgroundTintList = ColorStateList.valueOf(primaryColor)
                micButton.iconTint = ColorStateList.valueOf(onPrimaryColor)
                refreshModeUi()
            }
        }
    }

    private fun setIdleStatus() {
        statusRequiresSetupAction = false
        binding?.tvStatus?.text = when (dictationMode) {
            DictationMode.TAP_TO_SPEAK -> getString(R.string.ime_status_ready_tap)
            DictationMode.HOLD_TO_SPEAK -> getString(R.string.ime_status_ready_hold)
        }
    }

    private fun showActionableStatus(message: String) {
        statusResetJob?.cancel()
        statusRequiresSetupAction = true
        binding?.tvStatus?.text = message
    }

    private fun showTransientStatus(message: String) {
        statusResetJob?.cancel()
        statusRequiresSetupAction = false
        binding?.tvStatus?.text = message
        statusResetJob = serviceScope.launch {
            delay(2_200L)
            if (!recorder.isRecording && !isTranscribing && !statusRequiresSetupAction) {
                setIdleStatus()
            }
        }
    }

    private fun updateUndoEnabled() {
        binding?.btnUndo?.isEnabled = lastCommittedLength > 0
    }

    private fun deleteSingleChar() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
        }
        lastCommittedLength = 0
        updateUndoEnabled()
    }

    private fun startBackspaceRepeat() {
        stopBackspaceRepeat()
        backspaceRepeatJob = serviceScope.launch {
            delay(400L)
            while (isActive) {
                deleteSingleChar()
                delay(55L)
            }
        }
    }

    private fun stopBackspaceRepeat() {
        backspaceRepeatJob?.cancel()
        backspaceRepeatJob = null
    }

    private fun performEnterOrSendAction() {
        val ic = currentInputConnection ?: return
        val editorInfo = currentInputEditorInfo
        val imeAction = editorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val isMultiLine = ((editorInfo?.inputType ?: 0) and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0

        val handled = if (!isMultiLine && imeAction != EditorInfo.IME_ACTION_NONE && imeAction != EditorInfo.IME_ACTION_UNSPECIFIED) {
            sendDefaultEditorAction(true)
        } else {
            false
        }

        if (!handled) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
        lastCommittedLength = 0
        updateUndoEnabled()
    }

    private fun switchBackToPreviousKeyboard() {
        stopOngoingInteractions()
        val switched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            switchToPreviousInputMethod() || switchToNextInputMethod(false)
        } else {
            @Suppress("DEPRECATION")
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            val token = window?.window?.attributes?.token
            if (imm != null && token != null) {
                imm.switchToLastInputMethod(token) || imm.switchToNextInputMethod(token, false)
            } else {
                false
            }
        }

        if (!switched) {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showInputMethodPicker()
        }
    }

    private fun openCompanionApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    private fun stopOngoingInteractions() {
        stopBackspaceRepeat()
        statusResetJob?.cancel()
        recorder.cancelImmediately()
        isTranscribing = false
        updateMicVisualState(recording = false, transcribing = false)
    }

    private fun performKeyHaptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val minutes = totalSec / 60L
        val seconds = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
