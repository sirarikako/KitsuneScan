package com.kitsunescan.feature.output

import org.junit.Assert.assertEquals
import org.junit.Test

class OutputFilesTest {
    @Test fun sanitizesUnicodeNamesAndPreservesAllowedPunctuation() {
        assertEquals("数学_١_A._-9", safeOutputName("数学/١ A._-9"))
        assertEquals("KitsuneScan", safeOutputName(""))
        assertEquals("a".repeat(64), safeOutputName("a".repeat(75)))
    }

    @Test fun numberingUsesTheDocumentWidthAndOriginalPageNumber() {
        assertEquals("数学作业_001.png", pageImageName("数学作业", 1, 999))
        assertEquals("数学作业_999.png", pageImageName("数学作业", 999, 999))
        assertEquals("数学作业_0001.png", pageImageName("数学作业", 1, 1000))
        assertEquals("数学作业_1000.png", pageImageName("数学作业", 1000, 1000))
    }

    @Test fun documentsKeepTheirOwnNamesAndPageCounters() {
        val first = (1..2).map { pageImageName("Math notes", it, 2) }
        val second = (1..3).map { pageImageName("Language notes", it, 3) }
        assertEquals(
            listOf("Math_notes_001.png", "Math_notes_002.png", "Language_notes_001.png",
                "Language_notes_002.png", "Language_notes_003.png"),
            first + second
        )
    }
}
