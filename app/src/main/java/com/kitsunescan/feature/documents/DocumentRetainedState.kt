package com.kitsunescan.feature.documents

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import com.kitsunescan.core.data.PageRow

internal data class DocumentCoverSnapshot(
    val firstPage: PageRow?,
    val pageCount: Int
)

/**
 * Retains last confirmed cover page and page count per documentId so S01 cards never flash
 * the empty IMAGES icon while Room's observePages Flow emits its initial value on resubscription.
 */
@Stable
internal class DocumentCoverRegistry {
    private val covers = LinkedHashMap<String, DocumentCoverSnapshot>()

    fun update(documentId: String, pages: List<PageRow>) {
        val next = DocumentCoverSnapshot(firstPage = pages.firstOrNull(), pageCount = pages.size)
        if (covers[documentId] != next) {
            covers[documentId] = next
        }
    }

    fun get(documentId: String): DocumentCoverSnapshot? = covers[documentId]

    fun pruneDocuments(validDocumentIds: Set<String>) {
        covers.keys.retainAll(validDocumentIds)
    }

    internal fun trackedDocumentIds(): Set<String> = covers.keys.toSet()
}

/**
 * Retains scroll positions for S01 (grid and list independently) and S04 (per documentId)
 * across page navigation, while pruning deleted documents so stale state is not kept forever.
 */
@Stable
internal class DocumentScrollRegistry {
    val homeGridState = LazyGridState()
    val homeListState = LazyListState()
    val coverRegistry = DocumentCoverRegistry()
    private val detailGridStates = LinkedHashMap<String, LazyGridState>()

    fun detailGridState(documentId: String): LazyGridState =
        detailGridStates.getOrPut(documentId) { LazyGridState() }

    fun pruneDocuments(validDocumentIds: Set<String>) {
        detailGridStates.keys.retainAll(validDocumentIds)
        coverRegistry.pruneDocuments(validDocumentIds)
    }

    internal fun trackedDocumentIds(): Set<String> = detailGridStates.keys.toSet()
}

@Composable
internal fun rememberDocumentScrollRegistry(): DocumentScrollRegistry = remember { DocumentScrollRegistry() }
