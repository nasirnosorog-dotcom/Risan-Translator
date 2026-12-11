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
import java.util.ArrayDeque
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LangItem(val code: String, val label: String)

class TranslationManager {

    companion object {
        private const val MAX_RECENT_TRANSLATIONS = 80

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

    private val cache = LruCache<String, String>(800)
    private val recentLock = Any()
    private val recentQueue = ArrayDeque<String>(MAX_RECENT_TRANSLATIONS)
    private val recentSet = HashSet<String>(MAX_RECENT_TRANSLATIONS)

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
        synchronized(recentLock) {
            recentQueue.clear()
            recentSet.clear()
        }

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

    private fun recordRecentTranslation(translated: String) {
        val norm = TextFilter.sanitizeOcrText(translated).lowercase()
        if (norm.isEmpty()) return
        synchronized(recentLock) {
            if (recentSet.add(norm)) {
                recentQueue.addLast(norm)
                while (recentQueue.size > MAX_RECENT_TRANSLATIONS) {
                    val oldest = recentQueue.removeFirst()
                    recentSet.remove(oldest)
                }
            }
        }
    }

    private fun getRecentSnapshot(): Set<String> = synchronized(recentLock) {
        if (recentSet.isEmpty()) emptySet() else HashSet(recentSet)
    }

    fun shouldTranslate(rawText: String): Boolean {
        return TextFilter.shouldTranslate(
            rawText = rawText,
            sourceLang = currentSource,
            targetLang = currentTarget,
            recentTranslations = getRecentSnapshot()
        )
    }

    suspend fun translate(text: String): String? {
        val trimmed = TextFilter.sanitizeOcrText(text)
        if (!shouldTranslate(trimmed)) return null

        cache.get(trimmed)?.let { cached ->
            recordRecentTranslation(cached)
            return cached
        }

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
            val cleanResult = TextFilter.sanitizeOcrText(result)
            if (TextFilter.isValidTranslationOutput(trimmed, cleanResult)) {
                cache.put(trimmed, cleanResult)
                recordRecentTranslation(cleanResult)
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
        synchronized(recentLock) {
            recentQueue.clear()
            recentSet.clear()
        }
    }
}
