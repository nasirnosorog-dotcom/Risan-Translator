package com.silent.screentranslator

object TextFilter {

    val CANARY_COLOR_ARGB: Int = 0xFFFE01FE.toInt()

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val LATIN_WORD_REGEX = Regex("[A-Za-z\\u00C0-\\u024F]{2,}")
    private val MANGLED_OCR_TOKEN_REGEX = Regex(".*[A-Za-z][0-9][A-Za-z].*|^[0-9][A-Za-z]{3,}.*")
    private val EDGE_NOISE_CHARS = setOf('|', '~', '^', '¦', '¬', '\\', '_')
    private val STANDARD_PUNCTUATION = setOf(
        '.', ',', '!', '?', ';', ':', '\'', '"', '(', ')', '-', '*',
        '—', '–', '…', '«', '»', '/', '[', ']', '&', '+', '%', '$', '@', '#', '№',
        '、', '。', '「', '」', '『', '』', '！', '？', '・', '〜'
    )
    private val LATIN_SCRIPT_LANGS = setOf("en", "de", "fr", "es", "tr")
    private val CJK_SCRIPT_LANGS = setOf("ja", "zh", "ko")

    fun isLikelyCanaryPixel(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return r >= 235 && g <= 25 && b >= 235
    }

    fun sanitizeOcrText(raw: String): String {
        val collapsed = raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('\t', ' ')
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return collapsed.trim { ch -> ch in EDGE_NOISE_CHARS || ch.isWhitespace() }
    }

    private fun isChaoticCaseOcrToken(token: String): Boolean {
        if (token.length < 4) return false
        val hasLower = token.any { it.isLowerCase() }
        if (!hasLower) return false
        var internalUpperCount = 0
        for (i in 1 until token.length) {
            if (token[i].isUpperCase()) {
                internalUpperCount++
            }
        }
        return internalUpperCount >= 2
    }

    fun shouldTranslate(
        rawText: String,
        sourceLang: String,
        targetLang: String,
        recentTranslations: Set<String> = emptySet()
    ): Boolean {
        if (sourceLang == targetLang) return false

        val text = sanitizeOcrText(rawText)
        if (text.length < 2) return false

        val normalizedLower = text.lowercase()
        if (normalizedLower in recentTranslations) return false

        var letterCount = 0
        var cyrillicCount = 0
        var latinCount = 0
        var cjkOrKanaCount = 0
        var arabicCount = 0
        var digitCount = 0
        var weirdSymbolCount = 0
        var nonSpaceCount = 0

        for (ch in text) {
            if (!ch.isWhitespace()) {
                nonSpaceCount++
            }
            when {
                ch.isLetter() -> {
                    letterCount++
                    val code = ch.code
                    when {
                        code in 0x0400..0x04FF -> cyrillicCount++
                        (ch in 'A'..'Z') || (ch in 'a'..'z') || (code in 0x00C0..0x024F) -> latinCount++
                        code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || code in 0xAC00..0xD7AF -> cjkOrKanaCount++
                        code in 0x0600..0x06FF -> arabicCount++
                    }
                }
                ch.isDigit() -> digitCount++
                !ch.isWhitespace() && ch !in STANDARD_PUNCTUATION -> weirdSymbolCount++
            }
        }

        if (nonSpaceCount == 0) return false

        val minLetters = if (sourceLang in CJK_SCRIPT_LANGS) 1 else 2
        if (letterCount < minLetters) return false

        // Reject symbol soup / broken glyph noise
        if (weirdSymbolCount > 0 && weirdSymbolCount.toFloat() / nonSpaceCount > 0.15f) {
            return false
        }
        if (letterCount.toFloat() / nonSpaceCount < 0.45f) {
            return false
        }

        // Strict target-language guard: never re-translate already translated text
        if (targetLang == "ru" && cyrillicCount.toFloat() / letterCount > 0.20f) {
            return false
        }
        if (targetLang == "en" &&
            sourceLang !in LATIN_SCRIPT_LANGS &&
            latinCount.toFloat() / letterCount > 0.80f
        ) {
            return false
        }

        // Strict source-language script guard
        when {
            sourceLang in LATIN_SCRIPT_LANGS -> {
                if (latinCount.toFloat() / letterCount < 0.75f) return false
                if (!LATIN_WORD_REGEX.containsMatchIn(text)) return false

                // Reject OCR-mangled Cyrillic read as Latin+digits or chaotic casing
                // (e.g. "3a6bln", "BblHecTu", "NpHBeT")
                val tokens = text.split(" ").filter { tok -> tok.any { it.isLetter() } }
                if (tokens.isNotEmpty()) {
                    var mangledCount = 0
                    for (tok in tokens) {
                        val stripped = tok.trim { !it.isLetterOrDigit() }
                        if (MANGLED_OCR_TOKEN_REGEX.matches(stripped) ||
                            isChaoticCaseOcrToken(stripped)
                        ) {
                            mangledCount++
                        }
                    }
                    if (mangledCount.toFloat() / tokens.size > 0.30f) {
                        return false
                    }
                }
            }
            sourceLang in CJK_SCRIPT_LANGS -> {
                if (cjkOrKanaCount == 0 || cjkOrKanaCount.toFloat() / letterCount < 0.30f) {
                    return false
                }
            }
            sourceLang == "ru" -> {
                if (cyrillicCount.toFloat() / letterCount < 0.60f) return false
            }
            sourceLang == "ar" -> {
                if (arabicCount.toFloat() / letterCount < 0.50f) return false
            }
        }

        return true
    }

    fun isValidTranslationOutput(sourceText: String, translatedText: String): Boolean {
        val clean = sanitizeOcrText(translatedText)
        if (clean.isEmpty()) return false
        if (clean.equals(sourceText, ignoreCase = true)) return false
        val letters = clean.count { it.isLetter() }
        return letters >= 1
    }

    fun computeCaptureScale(screenW: Int, screenH: Int, maxCaptureSide: Int = 1600): Float {
        val maxSide = maxOf(screenW, screenH)
        if (maxSide <= 0) return 1f
        return if (maxSide > maxCaptureSide) {
            maxCaptureSide.toFloat() / maxSide.toFloat()
        } else {
            1f
        }
    }
}
