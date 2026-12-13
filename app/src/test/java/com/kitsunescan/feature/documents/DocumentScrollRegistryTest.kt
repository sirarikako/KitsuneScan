package com.kitsunescan.feature.documents

import com.kitsunescan.core.data.PageRow
import org.junit.Assert.*
import org.junit.Test

class DocumentScrollRegistryTest {

    @Test
    fun retainsPerDocumentDetailStateAndPrunesDeletedDocuments() {
        val registry = DocumentScrollRegistry()
        val stateA = registry.detailGridState("doc-a")
        val stateB = registry.detailGridState("doc-b")

        assertSame(stateA, registry.detailGridState("doc-a"))
        assertNotSame(stateA, stateB)
        assertEquals(setOf("doc-a", "doc-b"), registry.trackedDocumentIds())

        registry.pruneDocuments(setOf("doc-a"))
        assertEquals(setOf("doc-a"), registry.trackedDocumentIds())
        assertSame(stateA, registry.detailGridState("doc-a"))
        assertNotSame(stateB, registry.detailGridState("doc-b"))
    }

    @Test
    fun coverRegistryRetainsFirstPageAndCountUpdatesOnReorderAndPrunesDeletedDocs() {
        val registry = DocumentScrollRegistry()
        val p1 = PageRow(id = "p1", documentId = "doc-a", position = 0, sourceAssetId = "a1")
        val p2 = PageRow(id = "p2", documentId = "doc-a", position = 1, sourceAssetId = "a2")

        // Unloaded document has no snapshot yet (distinct from confirmed empty).
        assertNull(registry.coverRegistry.get("doc-a"))

        registry.coverRegistry.update("doc-a", listOf(p1, p2))
        val snap1 = registry.coverRegistry.get("doc-a")
        assertEquals("p1", snap1?.firstPage?.id)
        assertEquals(2, snap1?.pageCount)

        // Reordering updates the cover page.
        registry.coverRegistry.update("doc-a", listOf(p2, p1))
        assertEquals("p2", registry.coverRegistry.get("doc-a")?.firstPage?.id)

        // Confirmed empty document records pageCount = 0 with null firstPage.
        registry.coverRegistry.update("doc-empty", emptyList())
        val emptySnap = registry.coverRegistry.get("doc-empty")
        assertNotNull(emptySnap)
        assertNull(emptySnap?.firstPage)
        assertEquals(0, emptySnap?.pageCount)

        // Pruning removes deleted documents.
        registry.pruneDocuments(setOf("doc-a"))
        assertEquals(setOf("doc-a"), registry.coverRegistry.trackedDocumentIds())
        assertNull(registry.coverRegistry.get("doc-empty"))
    }
}
