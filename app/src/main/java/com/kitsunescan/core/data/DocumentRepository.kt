package com.kitsunescan.core.data

import androidx.room.withTransaction
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.engine.output.SizeOrientation
import com.kitsunescan.engine.renderer.Quad
import kotlinx.coroutines.CancellationException
import java.util.UUID

class EditConflictException : IllegalStateException("The page or draft has changed")

/** Immutable revisions; only the head and draft pointers are mutable. */
class DocumentRepository internal constructor(private val db: ScanDatabase, private val defaultSize: (String)->MmSize? = { null }) {
    internal interface ThumbnailLifecycleListener {
        fun onPageCommitted(pageId: String, revisionId: String)
        fun onPagesDeleted(pageIds: Set<String>)
    }

    @Volatile internal var thumbnailLifecycle: ThumbnailLifecycleListener? = null

    internal var requestAssetCleanup: () -> Unit = {}

    private fun RestorationRow.assetIds() =
        listOfNotNull(inputAssetId, outputAssetId, binaryReferenceAssetId, rgbReferenceAssetId)

    private suspend fun markRemoved(ids: List<String>) {
        for (batch in ids.distinct().chunked(500)) assets.markOrphans(batch)
    }

    private val dao = db.documents()
    private val assets = db.assets()
    private fun id() = UUID.randomUUID().toString()
    private fun now() = System.currentTimeMillis()

    internal fun observeCovers() = dao.observeCovers()
    internal fun observePagesWithHeads(documentId: String) = dao.observePagesWithHeads(documentId)
    fun observeDocuments() = dao.observeDocuments()
    fun observePages(documentId: String) = dao.observePages(documentId)
    internal suspend fun pageDocumentId(pageId: String): String = checkNotNull(dao.page(pageId)).documentId
    fun observeDrafts() = dao.observeDrafts()
    fun observeRecoverableDrafts() = dao.observeRecoverableDrafts()

    suspend fun createDocument(name: String): DocumentRow = createDocument(name, id())

    internal suspend fun createDocument(name: String, documentId: String): DocumentRow {
        require(name.isNotBlank())
        val t = now()
        val row = DocumentRow(documentId, name.trim(), t, t)
        dao.insertDocument(row)
        return row
    }

    internal fun notifyPagesCommitted(committed: List<Pair<String, String>>) {
        val listener = thumbnailLifecycle ?: return
        for ((pageId, revisionId) in committed) {
            listener.onPageCommitted(pageId, revisionId)
        }
    }

    suspend fun appendPage(
        documentId: String, sourceAssetId: String, width: Int, height: Int,
        pdfPageIndex: Int? = null,
        physicalWidthMm: Double? = null, physicalHeightMm: Double? = null,
        beforePageId: String? = null
    ): PageRow {
        val (page, revisionId) = db.withTransaction {
            appendPageInTx(documentId, sourceAssetId, width, height, pdfPageIndex, physicalWidthMm, physicalHeightMm, beforePageId)
        }
        thumbnailLifecycle?.onPageCommitted(page.id, revisionId)
        return page
    }

    internal suspend fun appendPageInTx(
        documentId: String, sourceAssetId: String, width: Int, height: Int,
        pdfPageIndex: Int? = null,
        physicalWidthMm: Double? = null, physicalHeightMm: Double? = null,
        beforePageId: String? = null
    ): Pair<PageRow, String> {
        checkNotNull(dao.document(documentId))
        val asset = requireReady(sourceAssetId)
        require(width > 0 && height > 0)
        require((asset.kind == "IMAGE" && pdfPageIndex == null) ||
            (asset.kind == "PDF" && pdfPageIndex != null && pdfPageIndex >= 0))
        val position = if (beforePageId == null) dao.nextPosition(documentId) else {
            val following = dao.pages(documentId).dropWhile { it.id != beforePageId }
            val insertion = following.first().position
            // Shift only the suffix, in descending order to respect the unique index.
            following.asReversed().forEach { dao.setPosition(it.id, it.position + 1) }
            insertion
        }
        val page = PageRow(id(), documentId, position, sourceAssetId, pdfPageIndex)
        dao.insertPage(page)
        val inherited = if (asset.kind == "IMAGE") defaultSize(documentId)?.let { SizeOrientation.matching(it, width, height) } else null
        val geometry = GeometryRow(id(), page.id, width, height, "{\"type\":\"identity\"}",
            physicalWidthMm ?: inherited?.width, physicalHeightMm ?: inherited?.height,
            if (physicalWidthMm != null) "PDF" else if (inherited != null) "USER_DEFAULT" else "UNKNOWN")
        dao.insertGeometry(geometry.workingGrid())
        val revision = EditRevisionRow(id(), page.id, geometry.id, createdAt = now())
        dao.insertRevision(revision)
        dao.insertHead(PageHeadRow(page.id, revision.id))
        dao.touch(documentId, now())
        return page to revision.id
    }

    suspend fun rename(documentId: String, name: String) {
        require(name.isNotBlank())
        check(dao.rename(documentId, name.trim(), now()) == 1)
    }

    suspend fun movePage(documentId: String, pageId: String, direction: Int) = db.withTransaction {
        require(direction == -1 || direction == 1)
        val pages = dao.pages(documentId)
        val index = pages.indexOfFirst { it.id == pageId }
        require(index >= 0)
        val destination = index + direction
        if (destination !in pages.indices) return@withTransaction
        val a = pages[index]
        val b = pages[destination]
        // Use an unused temporary position to satisfy the unique index at every step.
        dao.setPosition(a.id, -1)
        dao.setPosition(b.id, a.position)
        dao.setPosition(a.id, b.position)
        dao.touch(documentId, now())
    }

    /** Move one page to another page's position, atomically and only against the displayed order. */
    suspend fun reorderPages(documentId: String, pageId: String, targetId: String, expected: List<String>) = db.withTransaction {
        val pages = dao.pages(documentId)
        val order = pages.map { it.id }
        require(order == expected)
        val from = order.indexOf(pageId)
        val to = order.indexOf(targetId)
        require(from >= 0 && to >= 0)
        if (from == to) return@withTransaction
        val result = order.toMutableList().apply { removeAt(from); add(to, pageId) }
        // Temporary unique negative positions avoid unique-index collisions in either direction.
        pages.forEachIndexed { index, page -> dao.setPosition(page.id, -index - 1) }
        result.forEachIndexed { index, id -> dao.setPosition(id, index) }
        dao.touch(documentId, now())
    }

    /** Explicit user deletion removes metadata only. Shared/private assets are retained until safe GC. */
    suspend fun deletePages(documentId: String, pageIds: Set<String>) = db.withTransaction {
        require(pageIds.isNotEmpty())
        checkNotNull(dao.document(documentId))
        if (db.jobs().activeJobsForDocument(documentId).isNotEmpty()) throw EditConflictException()
        val pages = dao.pages(documentId)
        require(pageIds.all { id -> pages.any { it.id == id } })
        val affectedJobIds = db.jobs().jobIdsForPages(pageIds)
        for (page in pages.filter { it.id in pageIds }) {
            db.jobs().deleteInactiveItemsForPage(page.id)
            removePageGraph(page.id)
        }
        val timestamp = now()
        for (jobId in affectedJobIds) {
            val job = db.jobs().getJob(jobId) ?: continue
            val remaining = db.jobs().items(jobId)
            if (remaining.isEmpty()) {
                db.jobs().deleteJob(jobId)
                continue
            }
            val total = remaining.size
            val completed = remaining.count { it.status == BatchItemStatus.COMPLETED }
            val failed = remaining.count {
                it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT
            }
            val pending = remaining.count { it.status == BatchItemStatus.PENDING }
            val nextStatus = when (job.status) {
                BatchJobStatus.PAUSED_INTERRUPTED -> when {
                    pending > 0 -> BatchJobStatus.PAUSED_INTERRUPTED
                    failed > 0 && completed > 0 -> BatchJobStatus.PARTIAL_FAILED
                    failed > 0 -> BatchJobStatus.FAILED
                    completed > 0 -> BatchJobStatus.COMPLETED
                    else -> BatchJobStatus.CANCELLED
                }
                BatchJobStatus.PARTIAL_FAILED, BatchJobStatus.FAILED -> when {
                    failed == 0 && completed > 0 -> BatchJobStatus.COMPLETED
                    failed > 0 && completed > 0 -> BatchJobStatus.PARTIAL_FAILED
                    failed > 0 -> BatchJobStatus.FAILED
                    else -> job.status
                }
                else -> job.status
            }
            db.jobs().updateJobSummary(jobId, nextStatus, total, completed, failed, timestamp)
        }
        // Existing positions are nonnegative; compact in ascending order without collisions.
        dao.pages(documentId).forEachIndexed { index, page ->
            if (page.position != index) dao.setPosition(page.id, index)
        }
        dao.touch(documentId, timestamp)
    }.also {
        notifyPagesDeleted(pageIds)
    }

    suspend fun deleteDocuments(documentIds: Set<String>) {
        val deletedPageIds = db.withTransaction { deleteDocumentsInTransaction(documentIds) }
        notifyPagesDeleted(deletedPageIds)
    }

    internal fun notifyPagesDeleted(pageIds: Set<String>) {
        requestAssetCleanup()
        if (pageIds.isNotEmpty()) thumbnailLifecycle?.onPagesDeleted(pageIds)
    }

    // Notify thumbnail listeners only after the outer transaction commits.
    internal suspend fun deleteDocumentsInTransaction(documentIds: Set<String>): Set<String> {
        require(documentIds.isNotEmpty())
        val removed = mutableSetOf<String>()
        for (documentId in documentIds) {
            checkNotNull(dao.document(documentId))
            if (db.jobs().activeJobsForDocument(documentId).isNotEmpty()) throw EditConflictException()
            db.jobs().deleteInactiveJobsForDocument(documentId)
            val imports = assets.importIds(documentId)
            db.imports().deleteForDocument(documentId)
            markRemoved(imports)
            for (page in dao.pages(documentId)) {
                removed.add(page.id)
                removePageGraph(page.id)
            }
            check(dao.removeDocument(documentId) == 1)
        }
        return removed
    }

    private suspend fun removePageGraph(pageId: String) {
        val ids = listOf(checkNotNull(dao.page(pageId)).sourceAssetId) +
            assets.pageRestorations(pageId).flatMap { it.assetIds() }
        dao.removeDraft(pageId)
        dao.removeHead(pageId)
        dao.removeRevisions(pageId)
        dao.removeMasks(pageId)
        dao.removeRestorations(pageId)
        dao.removeAdjustments(pageId)
        dao.removeGeometry(pageId)
        check(dao.removePage(pageId) == 1)
        markRemoved(ids)
    }

    suspend fun finishDocument(documentId: String) {
        check(dao.finishDocument(documentId, now()) == 1)
    }

    suspend fun current(pageId: String): EditRevisionRow = db.withTransaction {
        val head = checkNotNull(dao.head(pageId))
        checkNotNull(dao.revision(head.revisionId))
    }

    fun observeHead(pageId: String) = dao.observeHead(pageId)

    suspend fun renderSnapshot(pageId: String, revisionId: String? = null): RenderSnapshot = db.withTransaction {
        loadRenderSnapshotInTx(pageId, revisionId)
    }

    internal suspend fun thumbnailMetadata(pageId: String, revisionId: String): PageThumbnailMetadata? =
        dao.thumbnailMetadata(pageId, revisionId)?.let { row ->
            val ready = row.sourceAssetState == "READY" &&
                (row.restorationBackend == null || row.restorationAssetState == "READY")
            PageThumbnailMetadata(
                geometry = row.geometry.workingGrid(),
                mock = row.restorationBackend == "MOCK",
                assetsReady = ready
            )
        }

    internal suspend fun headRevisionId(pageId: String): String? = dao.headRevisionId(pageId)

    internal suspend fun allPageIds(): List<String> = dao.allPageIds()

    internal suspend fun allPageHeadRevisions(): Map<String, String> =
        dao.allPageHeadRevisions().associate { it.pageId to it.revisionId }

    private suspend fun loadRenderSnapshotInTx(pageId: String, revisionId: String? = null): RenderSnapshot {
        val page = checkNotNull(dao.page(pageId))
        val revision = checkNotNull(dao.revision(revisionId ?: checkNotNull(dao.head(pageId)).revisionId))
        require(revision.pageId == pageId)
        validate(revision)
        val initial = checkNotNull(dao.initialGeometry(pageId)).workingGrid()
        return RenderSnapshot(page, revision, checkNotNull(dao.geometry(revision.geometryId)).workingGrid(),
            revision.restorationId?.let { checkNotNull(dao.restoration(it)) },
            revision.maskId?.let { checkNotNull(dao.mask(it)) },
            revision.adjustmentId?.let { checkNotNull(dao.adjustment(it)) },initial.width,initial.height,initial)
    }

    /** Resolve a render snapshot matching [geometryRevisionId], preferring an active draft revision. */
    suspend fun renderSnapshotForGeometry(pageId: String, geometryRevisionId: String): RenderSnapshot = db.withTransaction {
        val activeDraft = dao.draft(pageId)
        if (activeDraft != null) {
            val draftRevision = dao.revision(activeDraft.workingRevisionId)
            if (draftRevision != null && draftRevision.geometryId == geometryRevisionId) {
                return@withTransaction renderSnapshot(pageId, draftRevision.id)
            }
        }
        val headSnapshot = renderSnapshot(pageId)
        require(headSnapshot.geometry.id == geometryRevisionId) {
            "Snapshot geometry revision mismatch"
        }
        headSnapshot
    }

    /** One transaction even when the two faces were picked from different documents. */
    internal suspend fun revisionsCurrent(expected: Map<String, String>): Boolean = db.withTransaction {
        expected.all { (id, revision) -> dao.headRevisionId(id) == revision }
    }

    /** Capture only committed revisions, in document order, as one transaction. */
    suspend fun outputSnapshots(documentId:String,selected:Set<String>?=null):List<RenderSnapshot> = db.withTransaction {
        checkNotNull(dao.document(documentId))
        val pages=dao.pages(documentId)
        require(selected==null || (selected.isNotEmpty() && selected.all{id->pages.any{it.id==id}}))
        pages.filter{selected==null||it.id in selected}.map{renderSnapshot(it.id)}.also{require(it.isNotEmpty())}
    }

    /** Home multi-selection uses the same committed snapshots and document/page ordering. */
    suspend fun outputDocumentSnapshots(documentIds: List<String>): List<RenderSnapshot> = db.withTransaction {
        require(documentIds.isNotEmpty() && documentIds.distinct().size == documentIds.size)
        // Empty documents may remain after deleting their last page. Missing documents
        // and unreadable revisions still fail the transaction.
        documentIds.flatMap { id ->
            checkNotNull(dao.document(id))
            dao.pages(id).map { renderSnapshot(it.id) }
        }
    }

    /** Explicit batch confirmation, with optimistic checks and no overwrite of active drafts. */
    suspend fun setPhysicalSizes(documentId:String,expected:Map<String,String>,size:MmSize?,onlyUnknown:Boolean) {
        val committed = db.withTransaction {
            require(expected.isNotEmpty())
            val updated = mutableListOf<Pair<String, String>>()
            for((pageId,revisionId) in expected){
                val snap=renderSnapshot(pageId)
                require(snap.page.documentId==documentId)
                if(snap.revision.id!=revisionId)throw EditConflictException()
                if(onlyUnknown && snap.geometry.physicalWidthMm!=null)continue
                if(dao.draft(pageId)!=null)throw EditConflictException()
                val draft=beginDraft(pageId)
                // Batch sizes follow each page's own orientation so landscape pages never inherit portrait A4.
                val next=savePhysicalSize(draft,size?.let{SizeOrientation.matching(it,snap.geometry.width,snap.geometry.height)})
                if(next==draft)discardDraft(pageId,draft.token,draft.generation)
                else {
                    val rev = commitDraftInTx(pageId,next.token,next.generation)
                    updated.add(pageId to rev.id)
                }
            }
            updated
        }
        notifyPagesCommitted(committed)
        if (committed.isNotEmpty()) requestAssetCleanup()
    }

    /** Physical metadata changes preserve pixel geometry, restoration and mask; new immutable IDs. */
    suspend fun savePhysicalSize(draft:EditDraftRow,size:MmSize?):EditDraftRow = db.withTransaction {
        val active=requireDraft(draft.pageId,draft.token,draft.generation)
        val snap=renderSnapshot(active.pageId,active.workingRevisionId)
        val g=snap.geometry
        // Confirming inherited dimensions changes their trust even when the numbers match.
        val confirmDefault = size != null && g.physicalSource == "USER_DEFAULT"
        if(!confirmDefault && g.physicalWidthMm==size?.width && g.physicalHeightMm==size?.height)return@withTransaction active
        val next=g.copy(id=id(),physicalWidthMm=size?.width,physicalHeightMm=size?.height,
            physicalSource=if(size==null)"UNKNOWN" else "USER_CONFIRMED",physicalMappingJson=null)
        addGeometry(next)
        val restoration=snap.restoration?.copy(id=id(),geometryId=next.id)
        restoration?.let{addRestoration(it)}
        val mask=snap.mask?.copy(id=id(),geometryId=next.id)
        mask?.let{addMask(it)}
        saveDraft(active.pageId,active.token,active.generation,next.id,restoration?.id,mask?.id,snap.revision.adjustmentId)
    }

    /** Persist an immutable edit and its draft pointer in one database transaction. */
    suspend fun saveEditorChange(draft: EditDraftRow, geometry: GeometryRow?, adjustment: AdjustmentRow?): EditDraftRow =
        db.withTransaction {
            val active = requireDraft(draft.pageId, draft.token, draft.generation)
            val prior = checkNotNull(dao.revision(active.workingRevisionId))
            geometry?.let { require(it.pageId == draft.pageId) }
            val previousGeometry = checkNotNull(dao.geometry(prior.geometryId)).workingGrid()
            val effectiveGeometry = geometry?.takeUnless { it.hasEquivalentCropGeometry(previousGeometry) }
            adjustment?.let { require(it.pageId == draft.pageId) }
            if (effectiveGeometry != null) {
                // A different L1 starts a new processing chain. Old L2–L4 belong to the old revision.
                addGeometry(effectiveGeometry)
                return@withTransaction saveDraft(active.pageId, active.token, active.generation, effectiveGeometry.id)
            }
            if (adjustment == null) return@withTransaction active
            addAdjustment(adjustment)
            saveDraft(active.pageId, active.token, active.generation, prior.geometryId,
                prior.restorationId, prior.maskId, adjustment.id)
        }

    /** Publish the head and retire the S13 draft atomically. */
    internal suspend fun commitRestoration(
        draft: EditDraftRow,
        expectedRevisionId: String,
        row: RestorationRow,
        mask: MaskRow?
    ): EditRevisionRow = db.withTransaction {
        val applied = applyRestorationCandidate(draft, expectedRevisionId, row, mask)
        commitDraftInTx(applied.pageId, applied.token, applied.generation)
    }.also { revision ->
        requestAssetCleanup()
        thumbnailLifecycle?.onPageCommitted(draft.pageId, revision.id)
    }

    /** Stage a result against the exact draft that initiated processing, without advancing the head. */
    suspend fun applyRestorationCandidate(
        draft: EditDraftRow,
        expectedRevisionId: String,
        row: RestorationRow,
        mask: MaskRow? = null
    ): EditDraftRow =
        db.withTransaction {
            val active = requireDraft(draft.pageId, draft.token, draft.generation)
            if (active.workingRevisionId != expectedRevisionId) throw EditConflictException()
            val prior = checkNotNull(dao.revision(active.workingRevisionId))
            if (prior.geometryId != row.geometryId || !row.aligned) throw EditConflictException()
            if (mask != null) {
                require(mask.geometryId == prior.geometryId) { "Mask geometry does not match restoration geometry" }
                addMask(mask)
            }
            addRestoration(row)
            saveDraft(active.pageId, active.token, active.generation, prior.geometryId,
                row.id, mask?.id, adjustmentId = null)
        }

    /** Persist or clear an L3 recovery mask against the active draft's aligned restoration. */
    suspend fun saveMaskChange(
        draft: EditDraftRow,
        mask: MaskRow?,
        expectedRestorationId: String? = null
    ): EditDraftRow =
        db.withTransaction {
            val active = requireDraft(draft.pageId, draft.token, draft.generation)
            val prior = checkNotNull(dao.revision(active.workingRevisionId))
            val restoration = prior.restorationId?.let { dao.restoration(it) }
            if (restoration == null || !restoration.aligned || restoration.geometryId != prior.geometryId ||
                (expectedRestorationId != null && restoration.id != expectedRestorationId)) {
                throw EditConflictException()
            }
            if (mask != null) {
                require(mask.geometryId == prior.geometryId) { "Mask geometry does not match active geometry" }
                addMask(mask)
            }
            saveDraft(active.pageId, active.token, active.generation, prior.geometryId,
                prior.restorationId, mask?.id, prior.adjustmentId)
        }

    suspend fun document(documentId: String): DocumentRow? = dao.document(documentId)
    suspend fun pages(documentId: String): List<PageRow> = dao.pages(documentId)
    suspend fun hasActiveDraft(pageId: String): Boolean = dao.draft(pageId) != null

    /**
     * Atomically publish a single batch-restored page against its frozen committed head and geometry.
     * Rejects with [EditConflictException] if an active edit draft exists or the page head/geometry changed.
     */
    suspend fun commitBatchRestoration(
        pageId: String,
        expectedHeadRevisionId: String,
        expectedHeadGeneration: Long,
        row: RestorationRow
    ): EditRevisionRow = db.withTransaction {
        if (dao.draft(pageId) != null) throw EditConflictException()
        val head = dao.head(pageId) ?: throw EditConflictException()
        if (head.revisionId != expectedHeadRevisionId || head.generation != expectedHeadGeneration) {
            throw EditConflictException()
        }
        val prior = checkNotNull(dao.revision(head.revisionId))
        if (prior.geometryId != row.geometryId || !row.aligned) throw EditConflictException()
        addRestoration(row)
        val revision = EditRevisionRow(
            id = id(),
            pageId = pageId,
            geometryId = prior.geometryId,
            restorationId = row.id,
            maskId = null,
            adjustmentId = null,
            createdAt = now()
        )
        validate(revision)
        dao.insertRevision(revision)
        if (dao.advanceHead(pageId, expectedHeadGeneration, revision.id) != 1) {
            throw EditConflictException()
        }
        compactPage(pageId, revision.id)
        dao.touch(checkNotNull(dao.page(pageId)).documentId, now())
        revision
    }.also { revision ->
        requestAssetCleanup()
        thumbnailLifecycle?.onPageCommitted(pageId, revision.id)
    }

    suspend fun selectDraftRevision(draft: EditDraftRow, revisionId: String): EditDraftRow = db.withTransaction {
        val active = requireDraft(draft.pageId, draft.token, draft.generation)
        if (checkNotNull(dao.head(draft.pageId)).generation != active.baseGeneration) throw EditConflictException()
        val revision = checkNotNull(dao.revision(revisionId))
        require(revision.pageId == draft.pageId)
        validate(revision)
        if (dao.advanceDraft(draft.pageId, draft.token, draft.generation, revisionId, now()) != 1)
            throw EditConflictException()
        checkNotNull(dao.draft(draft.pageId))
    }

    suspend fun addGeometry(row: GeometryRow) = db.withTransaction {
        checkNotNull(dao.page(row.pageId))
        require(row.width > 0 && row.height > 0 && row.transformJson.isNotBlank())
        require((row.physicalWidthMm == null) == (row.physicalHeightMm == null))
        row.physicalWidthMm?.let { require(it.isFinite() && it > 0) }
        row.physicalHeightMm?.let { require(it.isFinite() && it > 0) }
        dao.insertGeometry(row.workingGrid())
    }

    suspend fun addRestoration(row: RestorationRow) = db.withTransaction {
        val geometry = checkNotNull(dao.geometry(row.geometryId)).workingGrid()
        requireReady(row.inputAssetId)
        require(requireReady(row.outputAssetId).kind == "RESTORATION")
        require(row.width > 0 && row.height > 0)
        require(!row.aligned || (row.width == geometry.width && row.height == geometry.height))
        row.rgbReferenceAssetId?.let {
            require(row.binaryReferenceAssetId == null && row.whiteBackground == null)
            require(row.aligned && requireReady(it).kind == "RGB_REFERENCE")
        }
        row.binaryReferenceAssetId?.let {
            require(row.aligned && requireReady(it).kind == "BINARY_REFERENCE")
        }
        require(row.whiteBackground == null || row.whiteBackground in 0..255)
        dao.insertRestoration(row)
    }

    suspend fun addMask(row: MaskRow) = db.withTransaction {
        checkNotNull(dao.geometry(row.geometryId))
        dao.insertMask(row)
    }

    suspend fun addAdjustment(row: AdjustmentRow) = db.withTransaction {
        checkNotNull(dao.page(row.pageId))
        dao.insertAdjustment(row)
    }

    suspend fun beginDraft(pageId: String): EditDraftRow = db.withTransaction {
        dao.draft(pageId) ?: createDraft(checkNotNull(dao.head(pageId)))
    }

    /** Check the thumbnail's committed selection in the same transaction that chooses the draft. */
    internal suspend fun beginDraftFromThumbnail(
        page: PageRow,
        expectedHead: PageHeadRow
    ): Pair<EditDraftRow, Boolean> = db.withTransaction {
        dao.draft(page.id)?.let { return@withTransaction it to false }
        val head = checkNotNull(dao.head(page.id))
        val currentPage = dao.page(page.id)
        val matches = head == expectedHead && currentPage != null && currentPage.documentId == page.documentId &&
            currentPage.sourceAssetId == page.sourceAssetId && currentPage.pdfPageIndex == page.pdfPageIndex
        createDraft(head) to matches
    }

    private suspend fun createDraft(head: PageHeadRow): EditDraftRow {
        val row = EditDraftRow(head.pageId, head.revisionId, head.generation, head.revisionId, id(), 0, now())
        dao.insertDraft(row)
        return row
    }

    // Keep UUID-compatible keys. After process death a discard can still identify only
    // this session's writes, without touching older saved history or relying on wall time.
    private fun draftRevisionId(token: String, generation: Long) =
        UUID.nameUUIDFromBytes("edit/$token/$generation".toByteArray()).toString()

    /** Call after debouncing UI edits; generation and token prevent delayed writes. */
    suspend fun saveDraft(
        pageId: String, token: String, expectedGeneration: Long,
        geometryId: String, restorationId: String? = null,
        maskId: String? = null, adjustmentId: String? = null
    ): EditDraftRow = db.withTransaction {
        val draft = requireDraft(pageId, token, expectedGeneration)
        val head = checkNotNull(dao.head(pageId))
        if (head.generation != draft.baseGeneration) throw EditConflictException()
        val revision = EditRevisionRow(
            draftRevisionId(token, expectedGeneration), pageId, geometryId,
            restorationId, maskId, adjustmentId, now()
        )
        validate(revision)
        dao.insertRevision(revision)
        if (dao.advanceDraft(pageId, token, expectedGeneration, revision.id, now()) != 1)
            throw EditConflictException()
        checkNotNull(dao.draft(pageId))
    }

    suspend fun commitDraft(pageId: String, token: String, expectedGeneration: Long): EditRevisionRow =
        db.withTransaction {
            commitDraftInTx(pageId, token, expectedGeneration)
        }.also { revision ->
            requestAssetCleanup()
            thumbnailLifecycle?.onPageCommitted(pageId, revision.id)
        }

    private suspend fun commitDraftInTx(pageId: String, token: String, expectedGeneration: Long): EditRevisionRow {
        val draft = requireDraft(pageId, token, expectedGeneration)
        val head = checkNotNull(dao.head(pageId))
        if (head.generation != draft.baseGeneration || head.revisionId != draft.baseRevisionId)
            throw EditConflictException()
        val revision = checkNotNull(dao.revision(draft.workingRevisionId))
        validate(revision)
        if (dao.advanceHead(pageId, draft.baseGeneration, revision.id) != 1) throw EditConflictException()
        check(dao.deleteDraft(pageId, token, expectedGeneration) == 1)
        compactPage(pageId, revision.id)
        dao.touch(checkNotNull(dao.page(pageId)).documentId, now())
        return revision
    }

    suspend fun discardDraft(pageId: String, token: String, expectedGeneration: Long) =
        db.withTransaction {
            val draft = requireDraft(pageId, token, expectedGeneration)
            check(dao.deleteDraft(pageId, token, expectedGeneration) == 1)
            if (draft.generation > 0) {
                compactPage(pageId, checkNotNull(dao.headRevisionId(pageId)), draft)
            }
        }.also { if (expectedGeneration > 0) requestAssetCleanup() }

    // Run once on the IO worker. Never carry a stale decision across transactions.
    internal suspend fun compactLegacyHistory(marker: java.io.File) {
        if (marker.exists()) return
        var complete = true
        for (head in dao.headsWithHistory()) {
            try {
                db.withTransaction {
                    val page = head.pageId
                    if (dao.head(page) != head || dao.draft(page) != null ||
                        dao.hasUnfinishedJob(page)) return@withTransaction
                    val current = dao.revision(head.revisionId) ?: return@withTransaction
                    if (current.pageId != page) return@withTransaction
                    if (dao.initialGeometry(page) == null) return@withTransaction
                    try {
                        validate(current)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IllegalStateException) {
                        // Missing or broken current assets. Preserve recovery options.
                        return@withTransaction
                    } catch (_: IllegalArgumentException) {
                        return@withTransaction
                    }
                    compactPage(page, current.id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Roll back this page and retry unfinished work on the next cold start.
                complete = false
            }
        }
        requestAssetCleanup()
        if (complete) marker.createNewFile()
    }

    // Called inside the head/draft transaction. Never flatten the surviving layer graph.
    private suspend fun compactPage(pageId: String, keep: String, discarded: EditDraftRow? = null) {
        check(dao.draft(pageId) == null && dao.headRevisionId(pageId) == keep)
        val candidates = dao.revisions(pageId).filter { it.id != keep }
        if (candidates.isEmpty()) return
        val owned = discarded?.let { draft ->
            val ids = candidates.mapTo(mutableSetOf()) { it.id }
            val matches = mutableSetOf<String>()
            // Imported generation counters are untrusted. Bound work on malformed
            // drafts and leave any unrecognised rows for the next successful save.
            val end = draft.generation
            val start = (end - maxOf(10_000L, ids.size.toLong())).coerceAtLeast(0L)
            for (generation in start until end) {
                val id = draftRevisionId(draft.token, generation)
                if (id in ids) matches += id
                if (matches.size == ids.size) break
            }
            matches
        }
        val results = mutableSetOf<String>()
        for (candidate in candidates) {
            if (owned != null && candidate.id !in owned) continue
            if (db.jobs().countActiveItemsReferencingRevision(candidate.id) != 0) continue
            check(dao.removeRevision(candidate.id) == 1)
            candidate.restorationId?.let { results.add(it) }
        }
        val removed = mutableListOf<String>()
        for (id in results) {
            val row = dao.restoration(id) ?: continue
            if (assets.pruneUnusedRestorations(id) == 1) removed.addAll(row.assetIds())
        }
        dao.pruneMasks(pageId)
        dao.pruneAdjustments(pageId)
        // Restore original uses this geometry even when no revision points to it.
        dao.initialGeometry(pageId)?.let { dao.pruneGeometry(pageId, it.id) }
        markRemoved(removed)
    }

    /** Restore a retained snapshot without mutating it; reject a stale caller or active draft. */
    suspend fun selectRevision(pageId: String, revisionId: String, expectedHeadGeneration: Long) =
        db.withTransaction {
            if (dao.draft(pageId) != null) throw EditConflictException()
            val revision = checkNotNull(dao.revision(revisionId))
            require(revision.pageId == pageId)
            validate(revision)
            if (dao.advanceHead(pageId, expectedHeadGeneration, revision.id) != 1) throw EditConflictException()
            dao.touch(checkNotNull(dao.page(pageId)).documentId, now())
        }.also {
            thumbnailLifecycle?.onPageCommitted(pageId, revisionId)
        }

    suspend fun head(pageId: String): PageHeadRow = checkNotNull(dao.head(pageId))

    /** Load all retained edit revisions for a page with pixel-geometry compatibility, availability, and deletion safety flags. */
    suspend fun pageRevisionHistory(
        pageId: String,
        currentRevisionId: String,
        currentGeometryId: String
    ): List<PageRevisionEntry> = db.withTransaction {
        val head = dao.head(pageId)
        val draft = dao.draft(pageId)
        val currentGeometry = dao.geometry(currentGeometryId)?.workingGrid()
        val revisions = dao.revisions(pageId)
        val canRemoveAny = revisions.size > 1
        revisions.map { rev ->
            val geometry = dao.geometry(rev.geometryId)?.workingGrid()
            var snapshot: RenderSnapshot? = null
            var unavailableReason: String? = null
            try {
                snapshot = loadRenderSnapshotInTx(pageId, rev.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                unavailableReason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            }
            val isCurrentWorking = rev.id == currentRevisionId
            val isCommittedHead = rev.id == head?.revisionId
            val isDraftBase = draft != null && rev.id == draft.baseRevisionId
            val referencedByBatch = db.jobs().countActiveItemsReferencingRevision(rev.id) > 0
            val geometryCompatible = when {
                rev.geometryId == currentGeometryId -> true
                geometry != null && currentGeometry != null -> geometry.hasEquivalentCropGeometry(currentGeometry)
                else -> false
            }
            PageRevisionEntry(
                revision = rev,
                geometry = geometry,
                snapshot = snapshot,
                isCurrentWorking = isCurrentWorking,
                isCommittedHead = isCommittedHead,
                isDraftBase = isDraftBase,
                geometryCompatible = geometryCompatible,
                canDelete = canRemoveAny && !isCurrentWorking && !isCommittedHead && !isDraftBase && !referencedByBatch,
                unavailableReason = unavailableReason
            )
        }
    }

    /**
     * Delete an unused historical revision metadata entry only.
     * Source assets, committed head, active draft base/working revisions, and active batch targets are never deleted.
     */
    suspend fun deleteHistoricalRevision(
        pageId: String,
        revisionId: String,
        expectedDraft: EditDraftRow? = null
    ) = db.withTransaction {
        val rev = checkNotNull(dao.revision(revisionId)) { "Revision not found" }
        require(rev.pageId == pageId) { "Revision does not belong to page" }
        val head = dao.head(pageId)
        require(head?.revisionId != revisionId) { "Cannot delete currently committed version" }
        val draft = dao.draft(pageId)
        if (expectedDraft != null && draft != expectedDraft) throw EditConflictException()
        require(draft == null || (draft.baseRevisionId != revisionId && draft.workingRevisionId != revisionId)) {
            "Cannot delete active draft version"
        }
        require(db.jobs().countActiveItemsReferencingRevision(revisionId) == 0) {
            "Cannot delete revision referenced by an active batch task"
        }
        require(dao.revisions(pageId).size > 1) { "Cannot delete the only version" }
        check(dao.removeRevision(revisionId) == 1)
        rev.restorationId?.let { id ->
            val row = checkNotNull(dao.restoration(id))
            if (assets.pruneUnusedRestorations(id) == 1) markRemoved(row.assetIds())
        }
        Unit
    }.also { requestAssetCleanup() }

    private suspend fun requireDraft(page: String, token: String, generation: Long): EditDraftRow {
        val draft = dao.draft(page) ?: throw EditConflictException()
        if (draft.token != token || draft.generation != generation) throw EditConflictException()
        return draft
    }

    private suspend fun requireReady(id: String): AssetRow =
        checkNotNull(assets.get(id)).also { check(it.state == "READY") }

    private suspend fun validate(revision: EditRevisionRow) {
        val page = checkNotNull(dao.page(revision.pageId))
        requireReady(page.sourceAssetId)
        val geometry = checkNotNull(dao.geometry(revision.geometryId))
        require(geometry.pageId == page.id)
        val restoration = revision.restorationId?.let { checkNotNull(dao.restoration(it)) }
        if (restoration != null) {
            require(restoration.geometryId == geometry.id)
            requireReady(restoration.outputAssetId)
        }
        revision.maskId?.let {
            val mask = checkNotNull(dao.mask(it))
            require(mask.geometryId == geometry.id && restoration?.aligned == true)
        }
        revision.adjustmentId?.let { require(checkNotNull(dao.adjustment(it)).pageId == page.id) }
    }
}

/** Shared pixel-geometry equality for crop commits and history; ignore IDs and physical metadata. */
internal fun GeometryRow.hasEquivalentCropGeometry(other: GeometryRow): Boolean {
    if (pageId != other.pageId || width != other.width || height != other.height) return false
    if (transformJson == other.transformJson) return true
    val a = runCatching { Quad.parse(transformJson).points }.getOrNull() ?: return false
    val b = runCatching { Quad.parse(other.transformJson).points }.getOrNull() ?: return false
    return a.indices.all { kotlin.math.abs(a[it] - b[it]) <= 0.000001f }
}

internal data class PageThumbnailMetadata(
    val geometry: GeometryRow,
    val mock: Boolean,
    val assetsReady: Boolean
)

data class PageRevisionEntry(
    val revision: EditRevisionRow,
    val geometry: GeometryRow?,
    val snapshot: RenderSnapshot?,
    val isCurrentWorking: Boolean,
    val isCommittedHead: Boolean,
    val isDraftBase: Boolean,
    val geometryCompatible: Boolean,
    val canDelete: Boolean,
    val unavailableReason: String? = null
) {
    val isAvailable: Boolean get() = snapshot != null && unavailableReason == null
}
