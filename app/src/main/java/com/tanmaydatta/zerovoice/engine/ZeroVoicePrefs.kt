package com.tanmaydatta.zerovoice.engine

import android.content.Context
import android.content.SharedPreferences

class ZeroVoicePrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var selectedLanguage: WhistleLanguage
        get() = WhistleLanguage.fromCode(prefs.getString(KEY_LANGUAGE, WhistleLanguage.ENGLISH.code))
        set(value) {
            prefs.edit().putString(KEY_LANGUAGE, value.code).apply()
        }

    var dictationMode: DictationMode
        get() = DictationMode.fromPrefValue(prefs.getString(KEY_MODE, DictationMode.TAP_TO_SPEAK.prefValue))
        set(value) {
            prefs.edit().putString(KEY_MODE, value.prefValue).apply()
        }

    companion object {
        private const val PREFS_NAME = "zero_voice_prefs"
        private const val KEY_LANGUAGE = "whistle_language"
        private const val KEY_MODE = "dictation_mode"
    }
}
