package com.galleryorg.app

import com.galleryorg.app.data.CategorySanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CategorySanitizerTest {

    @Test
    fun sanitizeFolderName_preservesValidNames() {
        assertEquals("SkyPhotos", CategorySanitizer.sanitizeFolderName("SkyPhotos"))
        assertEquals("Family Trips", CategorySanitizer.sanitizeFolderName("Family Trips"))
    }

    @Test
    fun sanitizeFolderName_stripsPathTraversalAndSlashes() {
        assertEquals("SkyPhotos", CategorySanitizer.sanitizeFolderName("../Sky/Photos"))
        assertEquals("abc", CategorySanitizer.sanitizeFolderName("a\\b/c"))
    }

    @Test
    fun sanitizeFolderName_removesIllegalFilesystemChars() {
        assertEquals("Food2025", CategorySanitizer.sanitizeFolderName("Food:2025?*<>|"))
    }

    @Test
    fun sanitizeFolderName_blankOrWhitespaceReturnsFallback() {
        assertEquals(
            CategorySanitizer.OTHER_CATEGORY,
            CategorySanitizer.sanitizeFolderName("   \t\n  ")
        )
        assertEquals(
            CategorySanitizer.UNCATEGORIZED_CATEGORY,
            CategorySanitizer.sanitizeFolderName("", fallback = CategorySanitizer.UNCATEGORIZED_CATEGORY)
        )
    }

    @Test
    fun sanitizeFolderName_clampsOverlyLongNameToMax40Chars() {
        val longName = "A".repeat(65)
        val sanitized = CategorySanitizer.sanitizeFolderName(longName)
        assertTrue("Expected length <= 40, got ${sanitized.length}", sanitized.length <= 40)
        assertEquals(40, sanitized.length)
    }
}
