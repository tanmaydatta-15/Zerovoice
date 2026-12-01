package com.tanmaydatta.zerovoice.engine

enum class DictationMode(val prefValue: String) {
    TAP_TO_SPEAK("tap"),
    HOLD_TO_SPEAK("hold");

    fun toggled(): DictationMode = when (this) {
        TAP_TO_SPEAK -> HOLD_TO_SPEAK
        HOLD_TO_SPEAK -> TAP_TO_SPEAK
    }

    companion object {
        fun fromPrefValue(value: String?): DictationMode {
            return entries.firstOrNull { it.prefValue == value } ?: TAP_TO_SPEAK
        }
    }
}
