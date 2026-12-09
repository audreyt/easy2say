package org.audreyt.v2s.android.spike

import android.content.res.AssetManager
import android.icu.text.Transliterator
import org.audreyt.v2s.android.core.TaiwanChineseNormalizer

/** Honors the requested Chinese script and localizes Traditional Chinese for Taiwan. */
internal class SystemChineseNormalizer(
    private val toTraditional: (String) -> String,
    private val toSimplified: (String) -> String,
    loadTaiwanPhrases: () -> String,
) {
    constructor(assets: AssetManager) : this(
        { traditional.transliterate(it) },
        { simplified.transliterate(it) },
        { assets.open("taigi/TWPhrases.txt").bufferedReader().use { it.readText() } },
    )

    private val taiwan by lazy(LazyThreadSafetyMode.NONE) {
        TaiwanChineseNormalizer(loadTaiwanPhrases(), toTraditional)
    }

    fun normalize(text: String, targetLanguageTag: String): String = when (
        TranslationLocalePolicy.requestedChineseOutputScript(targetLanguageTag)
    ) {
        ChineseOutputScript.TRADITIONAL -> if (
            LanguagePairRouter.displayTag(targetLanguageTag) == "zh-Hant-TW"
        ) {
            taiwan.normalize(text)
        } else {
            toTraditional(text)
        }
        ChineseOutputScript.SIMPLIFIED -> toSimplified(text)
        null -> text
    }

    companion object {
        private val traditional by lazy(LazyThreadSafetyMode.NONE) {
            Transliterator.getInstance("Hans-Hant")
        }
        private val simplified by lazy(LazyThreadSafetyMode.NONE) {
            Transliterator.getInstance("Hant-Hans")
        }
    }
}
