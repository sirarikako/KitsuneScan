package com.kitsunescan.feature.documents

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember

/**
 * Retains scroll positions for S01 (grid and list independently) and S04 (per documentId)
 * across page navigation, while pruning deleted documents so stale state is not kept forever.
 */
@Stable
internal class DocumentScrollRegistry {
    val homeGridState = LazyGridState()
    val homeListState = LazyListState()
    private val detailGridStates = LinkedHashMap<String, LazyGridState>()

    fun detailGridState(documentId: String): LazyGridState =
        detailGridStates.getOrPut(documentId) { LazyGridState() }

    fun pruneDocuments(validDocumentIds: Set<String>) {
        detailGridStates.keys.retainAll(validDocumentIds)
    }

    internal fun trackedDocumentIds(): Set<String> = detailGridStates.keys.toSet()
}

@Composable
internal fun rememberDocumentScrollRegistry(): DocumentScrollRegistry = remember { DocumentScrollRegistry() }
