package com.kitsunescan.feature.idcard

import com.kitsunescan.engine.output.*
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class CardLayoutTest {
    private val a = Face("a", 856, 540)
    private val b = Face("b", 540, 856)
    private val both = Faces(a, b)
    private val a4 = CardPlan(both, Paper.A4.mm, emptyList())

    @Test fun orderAndSingleSelection() {
        val pages = listOf("a", "b", "c", "d")
        assertEquals(listOf("a", "b"), initialIds(pages, null))
        assertEquals(listOf("b", "c"), initialIds(pages, linkedSetOf("d", "c", "b")))
        assertEquals(listOf("b"), initialIds(pages, setOf("b")))
        assertEquals(listOf("a"), initialIds(listOf("a"), null))
        assertTrue(initialIds(pages, emptySet()).isEmpty())
    }

    @Test fun rotationTravelsWithPageAndNeverRunsTwice() {
        assertEquals(0, a.turns)
        assertEquals(1, b.turns)
        val changed = both.put(Side.BACK, b.rotate())
        assertEquals(2, changed.back!!.turns)
        assertEquals(changed.back, changed.swap().front)
        assertEquals(changed, changed.swap().swap())
        assertEquals(a, a.rotate().rotate().rotate().rotate())
        assertTrue(b.rotate().showSizeHint(identityCard))
        assertFalse(b.rotate().rotate().showSizeHint(identityCard))
        assertTrue(runCatching { both.put(Side.FRONT, b) }.isFailure)
        val replacement = Face("c", 1079, 1712)
        assertEquals(1, both.put(Side.FRONT, replacement).front!!.turns)
        assertNull(both.put(Side.FRONT, null).front)
    }

    @Test fun fixedPhysicalSlotsAndPrinterBoundaries() {
        val front = a4.slots.getValue(Side.FRONT)
        val back = a4.slots.getValue(Side.BACK)
        assertEquals(62.2, front.left, .000001)
        assertEquals(79.52, front.top, .000001)
        assertEquals(85.6, front.width, .000001)
        assertEquals(53.98, back.height, .000001)
        assertEquals(30.0, back.top - front.bottom, .000001)
        assertEquals(242.64567, PrintLayout.points(front.width), .00001)
        assertEquals(153.01417, PrintLayout.points(front.height), .00001)
        assertEquals(2480, rasterPixels(a4.paper.width))
        assertEquals(3508, rasterPixels(a4.paper.height))
        for (paper in Paper.entries) assertTrue(a4.copy(paper = paper.mm).fits())
        assertFalse(a4.copy(paper = MmSize(85.0, 297.0)).fits())
        assertFalse(a4.copy(paper = MmSize(210.0, 136.0)).fits())
        val a6 = a4.copy(paper = Paper.A6.mm)
        val margin = Margins(0.0, 6.0, 0.0, 4.0)
        assertFalse(a6.fits(margin))
        val onlyBack = a6.copy(faces = Faces(back = b))
        assertTrue(onlyBack.fits(margin))
        assertEquals(a6.slots[Side.BACK], onlyBack.slots[Side.BACK])
        assertFalse(onlyBack.fits(Margins(0.0, 0.0, 0.0, 6.0)))
    }

    @Test fun fivePercentIsInclusiveAndMismatchNeverBlocksOutput() {
        a4.validate()
        for (width in listOf(8132, 8560, 8988)) {
            assertFalse(Face("crop", width, 5398).showSizeHint(identityCard))
            assertFalse(Face("vertical", 5398, width).showSizeHint(identityCard))
        }
        for (width in listOf(8131, 8989)) {
            val face = Face("outside", width, 5398)
            assertTrue(face.showSizeHint(identityCard))
            a4.copy(faces = Faces(face)).validate()
        }
        a4.copy(faces = Faces(a.rotate())).validate()
        assertTrue(runCatching { a4.copy(faces = Faces()).validate() }.isFailure)
        assertTrue(runCatching { a4.copy(paper = MmSize(80.0, 100.0)).validate() }.isFailure)
    }

    @Test fun independentWatermarkFieldsAndCalendarYear() {
        val day = LocalDate.of(2025, 12, 31)
        val off = Mark().edited("  测试  ")
        assertTrue(off.lines(day).isEmpty())
        val on = off.copy(date = true, restricted = true)
        assertEquals(listOf("2025-12-31", "仅限测试使用"), on.lines(day))
        assertEquals(listOf("仅限测试使用"), on.copy(date = false).lines(day))
        assertEquals(listOf("2025-12-31"), on.copy(restricted = false).lines(day))
        assertTrue(on.copy(date = false, purpose = " ").lines(day).isEmpty())
    }

    @Test fun purposeLimitPreservesWholeUnicodeCharactersAndSessionDraft() {
        val expected = "测".repeat(29) + "𠮷"
        val mark = Mark().edited(expected + "超出")
        assertEquals(expected, mark.purpose)
        assertTrue(mark.lines(LocalDate.now()).isEmpty())
        assertEquals(listOf("仅限${expected}使用"), mark.copy(restricted = true).lines(LocalDate.now()))
        assertEquals("合同  核验", mark.edited("合同\r\n核验").purpose)
    }

    @Test fun catalogOrderDimensionsLabelsAndA4Coordinates() {
        val rows = listOf(
            Triple(CardType.ID, CardSize(85.60, 53.98), 79.52),
            Triple(CardType.BANK, CardSize(85.60, 53.98), 79.52),
            Triple(CardType.SOCIAL, CardSize(85.60, 53.98), 79.52),
            Triple(CardType.PASSPORT, CardSize(125.0, 88.0), 104.50),
            Triple(CardType.DRIVER, CardSize(88.0, 60.0), 73.50),
            Triple(CardType.VEHICLE, CardSize(88.0, 60.0), 73.50),
            Triple(CardType.HOUSEHOLD, CardSize(140.0, 105.0), 28.50),
            Triple(CardType.CUSTOM, CardSize(85.60, 53.98), 79.52))
        assertEquals(rows.map { it.first }, CardType.entries.toList())
        assertEquals(8, CardType.entries.map { it.label }.distinct().size)
        assertSame(CardType.ID.size, CardType.SOCIAL.size)
        assertEquals(listOf(.035f,.035f,.035f,0f,.045f,.045f,0f,0f), CardType.entries.map { it.cornerFraction })
        rows.forEach { (type, mm, y) ->
            val spec = type.resolve()
            val plan = a4.copy(spec = spec)
            assertEquals(mm, spec.size)
            assertEquals(type != CardType.PASSPORT, spec.doubleSided)
            plan.validate()
            val front = plan.slots.getValue(Side.FRONT)
            assertEquals((210 - mm.width) / 2, front.left, .000001)
            assertEquals(y, front.top, .000001)
            assertEquals(mm.width, front.width, .000001)
            assertEquals(mm.height, front.height, .000001)
            if (spec.doubleSided) {
                val back = plan.slots.getValue(Side.BACK)
                assertEquals(163.50, back.top, .000001)
                assertEquals(plan.slots, plan.copy(faces = Faces(back = b)).slots)
            } else {
                assertFalse(plan.slots.containsKey(Side.BACK))
                assertNull(plan.activeFaces.back)
                assertTrue(runCatching { plan.copy(faces = Faces(back = b)).validate() }.isFailure)
            }
        }
    }

    @Test fun rawCustomFieldsDoNotRewriteCaretAndOnlyValidPairsUpdatePreview() {
        val start = CustomCard()
        assertTrue(start.doubleSided)
        var c = start.edit(true, "0.01").edit(false, "120")
        assertEquals(CardSize(.01,120.0), c.lastValid)
        val last = c.lastValid
        for (bad in listOf("", ".", "0", "0.00")) {
            val input = c.edit(true, bad)
            assertFalse(input.valid)
            assertEquals(bad, input.width)
            assertEquals(last, input.lastValid)
            assertSame(input, input.swap())
            val invalidHeight = c.edit(false, bad)
            assertSame(invalidHeight, invalidHeight.swap())
            assertEquals(last, invalidHeight.lastValid)
            assertEquals(CardSize(120.0, .01), input.edit(true, "0.01").swap().lastValid)
        }
        for (bad in listOf("-1","NaN","Infinity","1e3","1.222","foo","..")) assertEquals(c, c.edit(true, bad))
        c = c.edit(true, "62.").edit(false, "90")
        assertEquals("62.",c.width)
        assertTrue(c.valid)
        assertEquals(CardSize(90.0,62.0), c.swap().lastValid)
        assertEquals(c, c.swap().swap())
        assertEquals(0, CardType.CUSTOM.resolve(c.edit(true, "90")).initialTurns(20, 30))
        val spec = CardType.CUSTOM.resolve(c.copy(doubleSided = false))
        assertEquals(1, spec.initialTurns(90, 60))
        assertEquals(0, spec.initialTurns(60, 90))
        assertEquals(1, CardType.ID.resolve().initialTurns(60, 90))
        assertEquals(0, CardType.ID.resolve().initialTurns(60, 60))
        val plan = a4.copy(spec = spec)
        assertEquals(rasterPixels(90.0), plan.detailEdge(a))
        assertTrue(plan.fits())
        val huge = c.edit(true, "9".repeat(64))
        assertTrue(huge.valid)
        assertFalse(a4.copy(spec = CardType.CUSTOM.resolve(huge)).fits())
        val tooTall = c.edit(false, "140")
        assertFalse(a4.copy(faces = Faces(a), spec = CardType.CUSTOM.resolve(tooTall)).fits())
        assertTrue(a4.copy(faces = Faces(a), spec = CardType.CUSTOM.resolve(tooTall.copy(doubleSided = false))).fits())
    }

    @Test fun hiddenFaceIsRestoredUnlessExplicitlySelectedForTheActiveSlot() {
        val spec = CardType.PASSPORT.resolve()
        val stored = Faces(a.rotate(), b.rotate())
        assertEquals(Faces(stored.front), spec.active(stored))
        assertEquals(stored, CardType.ID.resolve().active(stored))
        val picked = checkNotNull(stored.back)
        assertEquals(Faces(picked), stored.assign(Side.FRONT, picked, spec))
        assertTrue(runCatching { stored.assign(Side.FRONT, picked, CardType.ID.resolve()) }.isFailure)
        val square = CardSize(55.0,55.0)
        assertFalse(Face("edge",105,100,0).showSizeHint(square))
        assertTrue(Face("outside",10501,10000,0).showSizeHint(square))
    }

    @Test fun cardPickerSearchFiltersCaseInsensitiveTrimmedAndPreservesOrder() {
        val docs = listOf(
            com.kitsunescan.core.data.DocumentRow("1", "身份证正反面", 10L, 40L, false),
            com.kitsunescan.core.data.DocumentRow("2", "Passport Scan", 20L, 30L, false),
            com.kitsunescan.core.data.DocumentRow("3", "my passport copy", 30L, 20L, false),
            com.kitsunescan.core.data.DocumentRow("4", "社保卡与身份证", 40L, 10L, false)
        )
        assertEquals(docs, filterCardDocuments(docs, ""))
        assertEquals(docs, filterCardDocuments(docs, "   \t  "))
        assertEquals(listOf("1", "4"), filterCardDocuments(docs, "身份证").map { it.id })
        assertEquals(listOf("1", "4"), filterCardDocuments(docs, "  身份证  ").map { it.id })
        assertEquals(listOf("2", "3"), filterCardDocuments(docs, "PASSPORT").map { it.id })
        assertEquals(listOf("2", "3"), filterCardDocuments(docs, "  pAsSpOrT ").map { it.id })
        assertEquals(listOf("2"), filterCardDocuments(docs, "Scan").map { it.id })
        assertTrue(filterCardDocuments(docs, "驾照").isEmpty())
        assertTrue(filterCardDocuments(emptyList(), "").isEmpty())
        assertTrue(filterCardDocuments(emptyList(), "身份证").isEmpty())
    }

    @Test fun cardPickerSystemBackPriorityOrder() {
        for (hasDoc in listOf(false, true)) {
            for (searchOpen in listOf(false, true)) {
                assertEquals(
                    CardPickerBackAction.HIDE_IME,
                    resolveCardPickerBackAction(imeVisible = true, hasSelectedDocument = hasDoc, searchOpen = searchOpen)
                )
            }
        }
        assertEquals(
            CardPickerBackAction.RETURN_TO_DOCUMENT_LIST,
            resolveCardPickerBackAction(imeVisible = false, hasSelectedDocument = true, searchOpen = true)
        )
        assertEquals(
            CardPickerBackAction.RETURN_TO_DOCUMENT_LIST,
            resolveCardPickerBackAction(imeVisible = false, hasSelectedDocument = true, searchOpen = false)
        )
        assertEquals(
            CardPickerBackAction.EXIT_SEARCH,
            resolveCardPickerBackAction(imeVisible = false, hasSelectedDocument = false, searchOpen = true)
        )
        assertEquals(
            CardPickerBackAction.DISMISS_SHEET,
            resolveCardPickerBackAction(imeVisible = false, hasSelectedDocument = false, searchOpen = false)
        )
    }

    @Test fun cardPickerListStateDistinguishesLoadingEmptyDocumentsAndNoSearchResults() {
        val doc = com.kitsunescan.core.data.DocumentRow("1", "身份证正反面", 10L, 20L, false)
        val docs = listOf(doc)

        // Loading takes precedence regardless of search state or query
        for (searchOpen in listOf(false, true)) {
            for (query in listOf("", "   ", "身份证")) {
                assertEquals(
                    CardPickerListState.LOADING,
                    resolveCardPickerListState(null, null, searchOpen, query)
                )
            }
        }

        // No documents at all must always show EMPTY_DOCUMENTS, even when searching a non-empty keyword
        assertEquals(
            CardPickerListState.EMPTY_DOCUMENTS,
            resolveCardPickerListState(emptyList(), emptyList(), searchOpen = false, query = "")
        )
        assertEquals(
            CardPickerListState.EMPTY_DOCUMENTS,
            resolveCardPickerListState(emptyList(), emptyList(), searchOpen = true, query = "")
        )
        assertEquals(
            CardPickerListState.EMPTY_DOCUMENTS,
            resolveCardPickerListState(emptyList(), emptyList(), searchOpen = true, query = "   ")
        )
        assertEquals(
            CardPickerListState.EMPTY_DOCUMENTS,
            resolveCardPickerListState(emptyList(), emptyList(), searchOpen = true, query = "Passport")
        )

        // Existing documents with content vs no matching search results
        assertEquals(
            CardPickerListState.CONTENT,
            resolveCardPickerListState(docs, docs, searchOpen = false, query = "")
        )
        assertEquals(
            CardPickerListState.CONTENT,
            resolveCardPickerListState(docs, docs, searchOpen = true, query = "  ")
        )
        assertEquals(
            CardPickerListState.CONTENT,
            resolveCardPickerListState(docs, docs, searchOpen = true, query = "身份证")
        )
        assertEquals(
            CardPickerListState.NO_SEARCH_RESULTS,
            resolveCardPickerListState(docs, emptyList(), searchOpen = true, query = "驾照")
        )
    }

    @Test fun cardPickerDetailTitleResolvesNameRetainsDuringExitAndFallsBack() {
        val names = mapOf(
            "doc-1" to "身份证扫描",
            "doc-2" to "Passport",
            "doc-blank" to "   "
        )
        val fallback = "选择页面"

        // Active lookup: loaded doc, unloaded map, missing doc, blank name
        assertEquals(
            "身份证扫描",
            resolveCardDetailTitle(names, "doc-1", retainedName = null, active = true, fallback = fallback)
        )
        assertEquals(
            fallback,
            resolveCardDetailTitle(emptyMap(), "doc-1", retainedName = null, active = true, fallback = fallback)
        )
        assertEquals(
            fallback,
            resolveCardDetailTitle(names, "missing", retainedName = null, active = true, fallback = fallback)
        )
        assertEquals(
            fallback,
            resolveCardDetailTitle(names, "doc-blank", retainedName = null, active = true, fallback = fallback)
        )
        assertEquals(
            fallback,
            resolveCardDetailTitle(emptyMap(), "doc-1", retainedName = "身份证扫描", active = true, fallback = fallback)
        )

        // Exit transition: retains previous document name without flickering or reading another doc
        assertEquals(
            "身份证扫描",
            resolveCardDetailTitle(emptyMap(), "doc-1", retainedName = "身份证扫描", active = false, fallback = fallback)
        )
        assertEquals(
            "Passport",
            resolveCardDetailTitle(names, "doc-2", retainedName = null, active = false, fallback = fallback)
        )
        assertEquals(
            fallback,
            resolveCardDetailTitle(names, "missing", retainedName = "  ", active = false, fallback = fallback)
        )
    }
}
