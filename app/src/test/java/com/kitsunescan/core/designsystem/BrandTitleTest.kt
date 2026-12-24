package com.kitsunescan.core.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test

class BrandTitleTest {
    @Test fun highlightsChineseBrandPrefix() {
        assertEquals(2, brandHighlightLength("冬狐扫描"))
    }

    @Test fun highlightsInternationalBrandPrefix() {
        assertEquals(7, brandHighlightLength("KitsuneScan"))
    }

    @Test fun fallsBackToPlainForOtherTitles() {
        assertEquals(0, brandHighlightLength("My Document"))
        assertEquals(0, brandHighlightLength(""))
    }
}
