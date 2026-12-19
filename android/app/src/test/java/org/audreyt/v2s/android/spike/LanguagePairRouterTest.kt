package org.audreyt.v2s.android.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguagePairRouterTest {
    @Test
    fun routesRegionalVariantsWhenPairLanguagesAreDistinct() {
        assertEquals(
            ConversationLane.PRIMARY,
            LanguagePairRouter.route("en-GB", "en-US", "zh-TW"),
        )
        assertEquals(
            ConversationLane.SECONDARY,
            LanguagePairRouter.route("zh-Hant-HK", "en-US", "zh-TW"),
        )
        assertEquals(
            ConversationLane.PRIMARY,
            LanguagePairRouter.route("cmn-Hant-TW", "zh-TW", "en-US"),
        )
    }

    @Test
    fun refusesUnknownAndLowInformationTags() {
        assertEquals(
            ConversationLane.UNKNOWN,
            LanguagePairRouter.route(null, "en-US", "zh-TW"),
        )
        assertEquals(
            ConversationLane.UNKNOWN,
            LanguagePairRouter.route("ja-JP", "en-US", "zh-TW"),
        )
    }

    @Test
    fun doesNotConfuseTraditionalAndSimplifiedChineseModels() {
        assertTrue(LanguagePairRouter.covers("zh-TW", listOf("zh-Hant-TW")))
        assertFalse(LanguagePairRouter.covers("zh-TW", listOf("zh-Hans-CN", "zh")))
    }

    @Test
    fun coversAndroidMandarinAliasWithoutCrossingScripts() {
        assertTrue(LanguagePairRouter.covers("zh-TW", listOf("cmn-Hant-TW")))
        assertFalse(LanguagePairRouter.covers("zh-CN", listOf("cmn-Hant-TW")))
    }

    @Test
    fun resolvesInstalledAliasesForRecognitionIntent() {
        val resolved = LanguagePairRouter.withInstalledLanguageTags(
            SpikeConfig(SpikeMode.CAPTION, "zh-TW", "en-US"),
            listOf("en-US", "cmn-Hant-TW"),
        )
        assertEquals("cmn-Hant-TW", resolved.primaryLanguageTag)
        assertEquals("en-US", resolved.secondaryLanguageTag)

        val unsupported = LanguagePairRouter.withInstalledLanguageTags(
            SpikeConfig(SpikeMode.CAPTION, "zh-CN", "en-US"),
            listOf("en-US", "cmn-Hant-TW"),
        )
        assertEquals("zh-CN", unsupported.primaryLanguageTag)
    }

    @Test
    fun downloadChoosesReportedTagWithoutCrossingScriptsOrLosingExactMatch() {
        val available = listOf("cmn-Hans-CN", "cmn-Hant-HK", "cmn-Hant-TW")
        assertEquals("cmn-Hant-TW", LanguagePairRouter.modelTag("zh-TW", available))
        assertEquals("zh-TW", LanguagePairRouter.modelTag("zh-TW", available + "zh-TW"))
        assertEquals("zh-TW", LanguagePairRouter.modelTag("zh-TW", listOf("cmn-Hans-CN")))
    }

    @Test
    fun refusesAmbiguousSameLanguageRegionalPair() {
        assertEquals(
            ConversationLane.UNKNOWN,
            LanguagePairRouter.route("en-CA", "en-US", "en-GB"),
        )
    }
}
