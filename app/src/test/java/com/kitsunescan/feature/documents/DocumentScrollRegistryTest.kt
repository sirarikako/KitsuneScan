package com.kitsunescan.feature.documents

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
}
