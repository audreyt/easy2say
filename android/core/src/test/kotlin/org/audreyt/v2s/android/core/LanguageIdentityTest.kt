package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageIdentityTest {
    @Test
    fun canonicalizesChineseToScripts() {
        assertEquals("zh-Hant", LanguageIdentity.canonicalLanguageID("zh-TW"))
        assertEquals("zh-Hant", LanguageIdentity.canonicalLanguageID("zh_Hant"))
        assertEquals("zh-Hant", LanguageIdentity.canonicalLanguageID("zh-HK"))
        assertEquals("zh-Hant", LanguageIdentity.canonicalLanguageID("cmn-Hant-TW"))
        assertEquals("zh-Hans", LanguageIdentity.canonicalLanguageID("cmn-Hans-CN"))
        assertEquals("zh-Hans", LanguageIdentity.canonicalLanguageID("zh-CN"))
        assertEquals("zh-Hans", LanguageIdentity.canonicalLanguageID("zh-Hans"))
        // Bare zh defaults to Traditional.
        assertEquals("zh-Hant", LanguageIdentity.canonicalLanguageID("zh"))
    }

    @Test
    fun canonicalizesEnglishToBase() {
        assertEquals("en", LanguageIdentity.canonicalLanguageID("en-US"))
        assertEquals("en", LanguageIdentity.canonicalLanguageID("en"))
    }

    @Test
    fun equivalence() {
        assertTrue(LanguageIdentity.areEquivalent("zh-TW", "zh-Hant"))
        assertTrue(LanguageIdentity.areEquivalent("en-US", "en"))
        assertFalse(LanguageIdentity.areEquivalent("zh-Hant", "en"))
        assertFalse(LanguageIdentity.areEquivalent("zh-Hant", "zh-Hans"))
    }

    @Test
    fun scriptScalars() {
        assertTrue(LanguageIdentity.isLatinScalar('a'.code))
        assertTrue(LanguageIdentity.isLatinScalar('é'.code))
        assertFalse(LanguageIdentity.isLatinScalar('中'.code))
        assertTrue(LanguageIdentity.isHanScalar('中'.code))
        assertTrue(LanguageIdentity.isCJKScalar('中'.code))
        assertTrue(LanguageIdentity.isCJKScalar('あ'.code))
        assertTrue(LanguageIdentity.isCJKScalar('한'.code))
        assertFalse(LanguageIdentity.isCJKScalar('a'.code))
    }
}
