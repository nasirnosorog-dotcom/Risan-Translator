package com.silent.screentranslator

import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LangItem(val code: String, val label: String)

class TranslationManager {

    companion object {
        val SUPPORTED_LANGUAGES = listOf(
            LangItem(TranslateLanguage.ENGLISH, "Английский (EN)"),
            LangItem(TranslateLanguage.RUSSIAN, "Русский (RU)"),
            LangItem(TranslateLanguage.JAPANESE, "Японский (JA)"),
            LangItem(TranslateLanguage.CHINESE, "Китайский (ZH)"),
            LangItem(TranslateLanguage.KOREAN, "Корейский (KO)"),
            LangItem(TranslateLanguage.GERMAN, "Немецкий (DE)"),
            LangItem(TranslateLanguage.FRENCH, "Французский (FR)"),
            LangItem(TranslateLanguage.SPANISH, "Испанский (ES)"),
            LangItem(TranslateLanguage.TURKISH, "Турецкий (TR)"),
            LangItem(TranslateLanguage.ARABIC, "Арабский (AR)")
        )
    }

    private var translator: Translator? = null
    private var currentSource: String = ""
    private var currentTarget: String = ""
    private var modelReady: Boolean = false

    private val cache = LruCache<String, String>(600)

    @Synchronized
    fun configure(sourceLang: String, targetLang: String) {
        if (sourceLang == currentSource && targetLang == currentTarget && translator != null) {
            return
        }
        translator?.close()
        currentSource = sourceLang
        currentTarget = targetLang
        modelReady = false
        cache.evictAll()

        if (sourceLang == targetLang) {
            translator = null
            return
        }

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(sourceLang)
            .setTargetLanguage(targetLang)
            .build()
        translator = Translation.getClient(options)
    }

    suspend fun ensureModelDownloaded(): Boolean {
        val client = translator ?: return false
        if (modelReady) return true
        return try {
            val conditions = DownloadConditions.Builder().build()
            suspendCancellableCoroutine<Unit> { cont ->
                client.downloadModelIfNeeded(conditions)
                    .addOnSuccessListener {
                        if (cont.isActive) cont.resume(Unit)
                    }
                    .addOnFailureListener { e ->
                        if (cont.isActive) cont.resumeWithException(e)
                    }
            }
            modelReady = true
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun areModelsDownloaded(sourceLang: String, targetLang: String): Boolean {
        val modelManager = RemoteModelManager.getInstance()
        val srcModel = TranslateRemoteModel.Builder(sourceLang).build()
        val tgtModel = TranslateRemoteModel.Builder(targetLang).build()

        suspend fun isDownloaded(model: TranslateRemoteModel): Boolean =
            suspendCancellableCoroutine { cont ->
                modelManager.isModelDownloaded(model)
                    .addOnSuccessListener { downloaded ->
                        if (cont.isActive) cont.resume(downloaded)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(false)
                    }
            }

        return isDownloaded(srcModel) && isDownloaded(tgtModel)
    }

    fun shouldTranslate(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.length < 2) return false
        if (currentSource == currentTarget) return false

        var letterCount = 0
        var cyrillicCount = 0
        var cjkOrKanaCount = 0

        for (ch in text) {
            if (ch.isLetter()) {
                letterCount++
                val code = ch.code
                if (code in 0x0400..0x04FF) cyrillicCount++
                if (code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || code in 0xAC00..0xD7AF) {
                    cjkOrKanaCount++
                }
            }
        }

        // Skip numbers, timestamps, icons, punctuation-only strings
        if (letterCount < 2) return false

        // If translating to Russian, skip text that is already predominantly Cyrillic
        if (currentTarget == TranslateLanguage.RUSSIAN &&
            cyrillicCount.toFloat() / letterCount > 0.65f
        ) {
            return false
        }

        // If source is Japanese/Chinese/Korean, avoid re-translating pure ASCII badges if unnecessary
        if ((currentSource == TranslateLanguage.JAPANESE ||
                currentSource == TranslateLanguage.CHINESE ||
                currentSource == TranslateLanguage.KOREAN) &&
            cjkOrKanaCount == 0
        ) {
            return false
        }

        return true
    }

    suspend fun translate(text: String): String? {
        val trimmed = text.trim()
        if (!shouldTranslate(trimmed)) return null

        cache.get(trimmed)?.let { return it }

        val client = translator ?: return null
        if (!modelReady) {
            val ok = ensureModelDownloaded()
            if (!ok) return null
        }

        return try {
            val result = suspendCancellableCoroutine<String> { cont ->
                client.translate(trimmed)
                    .addOnSuccessListener { translated ->
                        if (cont.isActive) cont.resume(translated)
                    }
                    .addOnFailureListener { e ->
                        if (cont.isActive) cont.resumeWithException(e)
                    }
            }
            val cleanResult = result.trim()
            if (cleanResult.isNotEmpty() && !cleanResult.equals(trimmed, ignoreCase = true)) {
                cache.put(trimmed, cleanResult)
                cleanResult
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun close() {
        translator?.close()
        translator = null
        cache.evictAll()
    }
}
