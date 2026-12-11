package com.silent.screentranslator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslatorLogicTest {

    @Test
    fun acceptsRealEnglishVisualNovelDialogue() {
        assertTrue(
            TextFilter.shouldTranslate(
                rawText = "Ah... I forgot to take out the trash... *yawn*",
                sourceLang = "en",
                targetLang = "ru"
            )
        )
    }

    @Test
    fun rejectsAlreadyTranslatedCyrillicText() {
        assertFalse(
            TextFilter.shouldTranslate(
                rawText = "Ах... Я забыл вынести мусор... *зевок*",
                sourceLang = "en",
                targetLang = "ru"
            )
        )
    }

    @Test
    fun rejectsMixedCyrillicAndLatinOcrGlitch() {
        assertFalse(
            TextFilter.shouldTranslate(
                rawText = "Ax... Я забыл вынести trash",
                sourceLang = "en",
                targetLang = "ru"
            )
        )
    }

    @Test
    fun rejectsLatinMangledCyrillicGibberish() {
        assertFalse(
            TextFilter.shouldTranslate(
                rawText = "3a6bln BblHecTu n0m0ru",
                sourceLang = "en",
                targetLang = "ru"
            )
        )
        assertFalse(
            TextFilter.shouldTranslate(
                rawText = "Ax... R 3a6bln BblHecTu Mycop",
                sourceLang = "en",
                targetLang = "ru"
            )
        )
    }

    @Test
    fun rejectsSymbolSoupAndArtifacts() {
        assertFalse(TextFilter.shouldTranslate("| | | --- ___ ~~~", "en", "ru"))
        assertFalse(TextFilter.shouldTranslate("...***###@@@", "en", "ru"))
        assertFalse(TextFilter.shouldTranslate("A 1 B 2", "en", "ru"))
    }

    @Test
    fun rejectsRecentlyProducedTranslations() {
        val recent = setOf("привет мир", "hello world")
        assertFalse(
            TextFilter.shouldTranslate(
                rawText = "Hello World",
                sourceLang = "en",
                targetLang = "ru",
                recentTranslations = recent
            )
        )
    }

    @Test
    fun acceptsJapaneseDialogue() {
        assertTrue(
            TextFilter.shouldTranslate(
                rawText = "あ…ゴミを出すのを忘れてた…",
                sourceLang = "ja",
                targetLang = "ru"
            )
        )
        assertFalse(
            TextFilter.shouldTranslate(
                rawText = "Ах, забыл вынести мусор",
                sourceLang = "ja",
                targetLang = "ru"
            )
        )
    }

    @Test
    fun canaryPixelDetectionWorksAccurately() {
        assertTrue(TextFilter.isLikelyCanaryPixel(TextFilter.CANARY_COLOR_ARGB))
        assertTrue(TextFilter.isLikelyCanaryPixel(0xFFF00AF0.toInt()))
        assertFalse(TextFilter.isLikelyCanaryPixel(0xFF0E1015.toInt()))
        assertFalse(TextFilter.isLikelyCanaryPixel(0xFFFFFFFF.toInt()))
    }

    @Test
    fun captureScalingPreservesBoundsForHighResScreens() {
        val scale = TextFilter.computeCaptureScale(3200, 1440, 1600)
        assertEquals(0.5f, scale, 0.001f)

        val noScale = TextFilter.computeCaptureScale(1280, 720, 1600)
        assertEquals(1.0f, noScale, 0.001f)
    }
}
