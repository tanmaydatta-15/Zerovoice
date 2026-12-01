package com.tanmaydatta.zerovoice

import com.tanmaydatta.zerovoice.engine.DictationMode
import com.tanmaydatta.zerovoice.engine.ModelStorageManager
import com.tanmaydatta.zerovoice.engine.WhistleLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

class ZeroVoiceUnitTest {

    @Test
    fun whistleLanguage_supportsAllSevenLanguages() {
        assertEquals(7, WhistleLanguage.entries.size)
        assertEquals(WhistleLanguage.ENGLISH, WhistleLanguage.fromCode("en"))
        assertEquals(WhistleLanguage.GERMAN, WhistleLanguage.fromCode("DE"))
        assertEquals(WhistleLanguage.FRENCH, WhistleLanguage.fromCode("fr"))
        assertEquals(WhistleLanguage.SPANISH, WhistleLanguage.fromCode("es"))
        assertEquals(WhistleLanguage.ITALIAN, WhistleLanguage.fromCode("it"))
        assertEquals(WhistleLanguage.DUTCH, WhistleLanguage.fromCode("nl"))
        assertEquals(WhistleLanguage.POLISH, WhistleLanguage.fromCode("pl"))
        assertEquals(WhistleLanguage.ENGLISH, WhistleLanguage.fromCode("unknown"))
    }

    @Test
    fun dictationMode_togglesBetweenTapAndHold() {
        assertEquals(DictationMode.HOLD_TO_SPEAK, DictationMode.TAP_TO_SPEAK.toggled())
        assertEquals(DictationMode.TAP_TO_SPEAK, DictationMode.HOLD_TO_SPEAK.toggled())
        assertEquals(DictationMode.HOLD_TO_SPEAK, DictationMode.fromPrefValue("hold"))
        assertEquals(DictationMode.TAP_TO_SPEAK, DictationMode.fromPrefValue("tap"))
    }

    @Test
    fun formatMegabytes_formatsWhistleSizeAccurately() {
        val bytes = (16.9 * 1024 * 1024).toLong()
        assertEquals("16.9 MB", ModelStorageManager.formatMegabytes(bytes))
    }
}
