package com.tanmaydatta.zerovoice.engine

import androidx.annotation.StringRes
import com.tanmaydatta.zerovoice.R

enum class WhistleLanguage(
    val code: String,
    val shortBadge: String,
    @StringRes val labelRes: Int,
) {
    ENGLISH("en", "EN", R.string.lang_english),
    GERMAN("de", "DE", R.string.lang_german),
    FRENCH("fr", "FR", R.string.lang_french),
    SPANISH("es", "ES", R.string.lang_spanish),
    ITALIAN("it", "IT", R.string.lang_italian),
    DUTCH("nl", "NL", R.string.lang_dutch),
    POLISH("pl", "PL", R.string.lang_polish);

    companion object {
        fun fromCode(code: String?): WhistleLanguage {
            if (code.isNullOrBlank()) return ENGLISH
            return entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ENGLISH
        }
    }
}
