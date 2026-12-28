package com.kitsunescan.core.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

private const val NO_ASSET_REFERENCES = """
    NOT EXISTS (SELECT 1 FROM pages WHERE sourceAssetId = assets.id)
    AND NOT EXISTS (SELECT 1 FROM pending_imports WHERE assetId = assets.id)
    AND NOT EXISTS (SELECT 1 FROM restorations WHERE inputAssetId = assets.id
        OR outputAssetId = assets.id OR binaryReferenceAssetId = assets.id OR rgbReferenceAssetId = assets.id)
"""

private const val SOURCE_KINDS = "kind IN ('IMAGE','PDF','RESTORATION','BINARY_REFERENCE','RGB_REFERENCE')"
private const val UNREFERENCED = SOURCE_KINDS + " AND " + NO_ASSET_REFERENCES

@Dao
internal interface AssetDao {
    @Insert suspend fun reserveRestore(rows: List<AssetRow>)

    @Query("DELETE FROM assets WHERE kind='RESTORE' AND state='RESTORE_PENDING' AND id IN (:ids)")
    suspend fun consumeRestoreReservations(ids: List<String>): Int

    @Query("UPDATE assets SET state='GC_PENDING' WHERE kind='RESTORE' AND state='RESTORE_PENDING' AND id IN (:ids)")
    suspend fun abandonRestore(ids: List<String>)

    // Only before exposing ScanData. A running restore must never be swept by ordinary GC.
    @Query("UPDATE assets SET state='GC_PENDING' WHERE kind='RESTORE' AND state='RESTORE_PENDING'")
    suspend fun abandonInterruptedRestores()

    // Only run the unrestricted pass at cold start, before any unpublished candidates exist.
    @Query("UPDATE assets SET state='GC_PENDING' WHERE state='READY' AND " + UNREFERENCED)
    suspend fun markLegacyOrphans()

    @Query("UPDATE assets SET state='GC_PENDING' WHERE id IN (:ids) AND state='READY' AND " + UNREFERENCED)
    suspend fun markOrphans(ids: List<String>)

    // Called only after removing the failed reservation in the same transaction.
    @Query("DELETE FROM assets WHERE id=:id AND kind IN ('IMAGE','PDF') AND state IN ('READY','BROKEN') AND " + UNREFERENCED)
    suspend fun removeFailedSource(id: String): Int

    @Query("SELECT id FROM assets WHERE state='GC_PENDING'")
    suspend fun pendingGarbage(): List<String>

    @Query("DELETE FROM assets WHERE id=:id AND state='GC_PENDING' AND " +
        "(" + SOURCE_KINDS + " OR kind='RESTORE') AND " + NO_ASSET_REFERENCES)
    suspend fun removeGarbage(id: String): Int

    @Query("SELECT assetId FROM pending_imports WHERE documentId=:documentId")
    suspend fun importIds(documentId: String): List<String>

    @Query("SELECT * FROM restorations WHERE geometryId IN (SELECT id FROM geometry WHERE pageId=:pageId)")
    suspend fun pageRestorations(pageId: String): List<RestorationRow>

    @Query("""
        DELETE FROM restorations WHERE (:target IS NULL OR id=:target)
        AND NOT EXISTS (SELECT 1 FROM edit_revisions WHERE restorationId=restorations.id)
        AND id NOT IN (SELECT i.outputRestorationId FROM processing_job_items i
            JOIN processing_jobs j ON i.jobId=j.id WHERE i.outputRestorationId IS NOT NULL
            AND j.status IN ('QUEUED','RUNNING','PAUSED_INTERRUPTED','PARTIAL_FAILED','FAILED'))
    """)
    suspend fun pruneUnusedRestorations(target: String?): Int

    @Query("""
        SELECT id FROM assets WHERE kind IN ('BINARY_REFERENCE','RGB_REFERENCE') AND NOT EXISTS (
            SELECT 1 FROM restorations WHERE binaryReferenceAssetId = assets.id OR rgbReferenceAssetId = assets.id
        )
    """)
    suspend fun orphanedBrushReferences(): List<String>

    @Query("""
        DELETE FROM assets WHERE id = :id AND kind IN ('BINARY_REFERENCE','RGB_REFERENCE') AND NOT EXISTS (
            SELECT 1 FROM restorations WHERE binaryReferenceAssetId = :id OR rgbReferenceAssetId = :id
        )
    """)
    suspend fun removeUnreferencedBrushReference(id: String): Int
    @Query("""
        DELETE FROM assets WHERE id = :id AND kind = 'RESTORATION' AND NOT EXISTS (
            SELECT 1 FROM restorations WHERE outputAssetId = :id OR inputAssetId = :id
        ) AND NOT EXISTS (SELECT 1 FROM pages WHERE sourceAssetId = :id)
    """)
    suspend fun removeUnreferencedRestoration(id: String): Int
    @Query("""
        DELETE FROM assets WHERE id = :id AND state = 'BROKEN' AND kind IN ('IMAGE','PDF')
        AND NOT EXISTS (SELECT 1 FROM pages WHERE sourceAssetId = :id)
    """)
    suspend fun removeBrokenImport(id: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM pages WHERE sourceAssetId = :id)")
    suspend fun hasSourcePages(id: String): Boolean

    @Insert suspend fun insert(row: AssetRow)
    @Query("SELECT * FROM assets WHERE id = :id") suspend fun get(id: String): AssetRow?
    @Query("SELECT * FROM assets WHERE state IN ('WRITING','PREPARED','READY') ORDER BY createdAt")
    suspend fun recoverable(): List<AssetRow>
    @Query("UPDATE assets SET state = 'PREPARED', byteCount = :size, sha256 = :hash WHERE id = :id AND state = 'WRITING'")
    suspend fun prepare(id: String, size: Long, hash: String): Int
    @Query("UPDATE assets SET state = 'READY', error = NULL WHERE id = :id AND state = 'PREPARED'")
    suspend fun ready(id: String): Int
    @Query("UPDATE assets SET state = 'BROKEN', error = :reason WHERE id = :id AND state IN ('WRITING','PREPARED','READY')")
    suspend fun broken(id: String, reason: String): Int
}

@Dao
internal interface ImportDao {
    @Insert suspend fun insert(row: PendingImportRow)
    @Query("SELECT * FROM pending_imports WHERE error IS NOT NULL")
    suspend fun failed(): List<PendingImportRow>
    @Query("SELECT * FROM pending_imports WHERE error IS NULL ORDER BY createdAt, assetId")
    suspend fun pending(): List<PendingImportRow>
    @Query("SELECT * FROM pending_imports WHERE assetId = :id")
    suspend fun get(id: String): PendingImportRow?
    @Query("UPDATE pending_imports SET error = :message WHERE assetId = :id")
    suspend fun fail(id: String, message: String)
    @Query("DELETE FROM pending_imports WHERE assetId = :id")
    suspend fun complete(id: String): Int
    @Query("DELETE FROM pending_imports WHERE documentId = :documentId")
    suspend fun deleteForDocument(documentId: String)
    @Query("SELECT * FROM pending_imports ORDER BY createdAt, assetId")
    fun observe(): Flow<List<PendingImportRow>>
}

data class RecoverableDraft(
    val pageId: String, val documentId: String, val name: String, val position: Int, val updatedAt: Long
)

internal data class PageWithHead(
    @androidx.room.Embedded val page: PageRow,
    @androidx.room.Embedded val head: PageHeadRow
)

internal data class DocumentCover(
    @androidx.room.Embedded val page: PageRow,
    @androidx.room.Embedded val head: PageHeadRow,
    val pageCount: Int
)

internal data class ThumbnailMetadataRow(
    @androidx.room.Embedded val geometry: GeometryRow,
    val restorationBackend: String?,
    val sourceAssetState: String,
    val restorationAssetState: String?
)

internal data class PageHeadIdRow(
    val pageId: String,
    val revisionId: String
)

@Dao
internal interface DocumentDao {
    @Query("SELECT * FROM documents WHERE draft = 0 ORDER BY id")
    suspend fun savedForRestore(): List<DocumentRow>

    @Query("SELECT * FROM pages ORDER BY documentId, position")
    suspend fun storagePages(): List<PageRow>

    @Query("""
        SELECT g.pageId, r.inputAssetId, r.outputAssetId, r.binaryReferenceAssetId, r.rgbReferenceAssetId
        FROM restorations r JOIN geometry g ON g.id = r.geometryId
    """)
    suspend fun storageReferences(): List<StorageReference>

    @Insert suspend fun insertDocument(row: DocumentRow)
    @Insert suspend fun insertPage(row: PageRow)
    @Insert suspend fun insertGeometry(row: GeometryRow)
    @Insert suspend fun insertRestoration(row: RestorationRow)
    @Insert suspend fun insertMask(row: MaskRow)
    @Insert suspend fun insertAdjustment(row: AdjustmentRow)
    @Insert suspend fun insertRevision(row: EditRevisionRow)
    @Insert suspend fun insertHead(row: PageHeadRow)
    @Insert suspend fun insertDraft(row: EditDraftRow)
    @Query("SELECT * FROM documents ORDER BY modifiedAt DESC, id")
    fun observeDocuments(): Flow<List<DocumentRow>>
    @Query("""
        SELECT p.*, h.*, summary.pageCount FROM
            (SELECT documentId, MIN(position) AS firstPosition, COUNT(*) AS pageCount
             FROM pages GROUP BY documentId) AS summary
        JOIN pages p ON p.documentId = summary.documentId AND p.position = summary.firstPosition
        JOIN page_heads h ON h.pageId = p.id
    """)
    fun observeCovers(): Flow<List<DocumentCover>>
    @Query("SELECT p.*, h.* FROM pages p JOIN page_heads h ON p.id = h.pageId WHERE p.documentId = :documentId ORDER BY p.position")
    fun observePagesWithHeads(documentId: String): Flow<List<PageWithHead>>
    @Query("SELECT * FROM pages WHERE documentId = :documentId ORDER BY position")
    fun observePages(documentId: String): Flow<List<PageRow>>
    @Query("SELECT * FROM documents WHERE id = :id") suspend fun document(id: String): DocumentRow?
    @Query("SELECT * FROM pages WHERE id = :id") suspend fun page(id: String): PageRow?
    @Query("SELECT id FROM pages") suspend fun allPageIds(): List<String>
    @Query("""SELECT h.* FROM page_heads h WHERE EXISTS
        (SELECT 1 FROM edit_revisions r WHERE r.pageId=h.pageId AND r.id!=h.revisionId)""")
    suspend fun headsWithHistory(): List<PageHeadRow>

    @Query("""SELECT EXISTS(SELECT 1 FROM processing_job_items i
        JOIN processing_jobs j ON i.jobId=j.id WHERE i.pageId=:pageId AND
        (i.status IN ('PENDING','RUNNING') OR
         j.status IN ('QUEUED','RUNNING','PAUSED_INTERRUPTED','PARTIAL_FAILED','FAILED')))""")
    suspend fun hasUnfinishedJob(pageId: String): Boolean

    @Query("SELECT pageId, revisionId FROM page_heads") suspend fun allPageHeadRevisions(): List<PageHeadIdRow>
    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM pages WHERE documentId = :documentId")
    suspend fun nextPosition(documentId: String): Int
    @Query("SELECT * FROM geometry WHERE id = :id") suspend fun geometry(id: String): GeometryRow?
    @Query("SELECT * FROM geometry WHERE pageId = :pageId AND transformJson = :identity ORDER BY rowid ASC LIMIT 1")
    suspend fun initialGeometry(pageId: String, identity: String = "{\"type\":\"identity\"}"): GeometryRow?
    @Query("SELECT * FROM restorations WHERE id = :id") suspend fun restoration(id: String): RestorationRow?
    @Query("SELECT * FROM masks WHERE id = :id") suspend fun mask(id: String): MaskRow?
    @Query("SELECT * FROM adjustments WHERE id = :id") suspend fun adjustment(id: String): AdjustmentRow?
    @Query("SELECT * FROM edit_revisions WHERE id = :id") suspend fun revision(id: String): EditRevisionRow?
    @Query("SELECT * FROM edit_revisions WHERE pageId = :pageId ORDER BY createdAt DESC, id DESC")
    suspend fun revisions(pageId: String): List<EditRevisionRow>
    @Query("SELECT * FROM edit_revisions WHERE pageId = :pageId ORDER BY createdAt DESC, id DESC")
    fun observeRevisions(pageId: String): Flow<List<EditRevisionRow>>
    @Query("""DELETE FROM masks WHERE geometryId IN (SELECT id FROM geometry WHERE pageId=:pageId)
        AND NOT EXISTS (SELECT 1 FROM edit_revisions WHERE maskId=masks.id)""")
    suspend fun pruneMasks(pageId: String)

    @Query("""DELETE FROM adjustments WHERE pageId=:pageId
        AND NOT EXISTS (SELECT 1 FROM edit_revisions WHERE adjustmentId=adjustments.id)""")
    suspend fun pruneAdjustments(pageId: String)

    @Query("""DELETE FROM geometry WHERE pageId=:pageId AND id!=:sourceId
        AND NOT EXISTS (SELECT 1 FROM edit_revisions WHERE geometryId=geometry.id)
        AND NOT EXISTS (SELECT 1 FROM restorations WHERE geometryId=geometry.id)
        AND NOT EXISTS (SELECT 1 FROM masks WHERE geometryId=geometry.id)
        AND NOT EXISTS (SELECT 1 FROM processing_job_items WHERE expectedGeometryId=geometry.id
            AND status IN ('PENDING','RUNNING'))""")
    suspend fun pruneGeometry(pageId: String, sourceId: String)

    @Query("DELETE FROM edit_revisions WHERE id = :revisionId")
    suspend fun removeRevision(revisionId: String): Int
    @Query("SELECT * FROM page_heads WHERE pageId = :id") suspend fun head(id: String): PageHeadRow?
    @Query("SELECT revisionId FROM page_heads WHERE pageId = :id") suspend fun headRevisionId(id: String): String?
    @Query("SELECT * FROM page_heads WHERE pageId = :id") fun observeHead(id: String): Flow<PageHeadRow?>
    @Query("""
        SELECT g.*, r.actualBackend AS restorationBackend,
               src.state AS sourceAssetState,
               restAsset.state AS restorationAssetState
        FROM edit_revisions rev
        JOIN pages p ON p.id = rev.pageId
        JOIN geometry g ON g.id = rev.geometryId
        JOIN assets src ON src.id = p.sourceAssetId
        LEFT JOIN restorations r ON r.id = rev.restorationId
        LEFT JOIN assets restAsset ON restAsset.id = r.outputAssetId
        WHERE rev.id = :revisionId AND rev.pageId = :pageId
    """)
    suspend fun thumbnailMetadata(pageId: String, revisionId: String): ThumbnailMetadataRow?
    // Cold start only. Never unlock an editor while it can still publish changes.
    @Query("""DELETE FROM edit_drafts WHERE workingRevisionId = baseRevisionId
        AND EXISTS (SELECT 1 FROM page_heads h WHERE h.pageId = edit_drafts.pageId
            AND h.revisionId = edit_drafts.baseRevisionId AND h.generation = edit_drafts.baseGeneration)""")
    suspend fun releaseUnchangedDrafts(): Int

    @Query("SELECT * FROM edit_drafts WHERE pageId = :id") suspend fun draft(id: String): EditDraftRow?
    @Query("SELECT * FROM edit_drafts ORDER BY updatedAt DESC") fun observeDrafts(): Flow<List<EditDraftRow>>
    @Query("""SELECT d.pageId, p.documentId, doc.name, p.position, d.updatedAt
        FROM edit_drafts d JOIN pages p ON d.pageId = p.id JOIN documents doc ON p.documentId = doc.id
        WHERE d.workingRevisionId != d.baseRevisionId ORDER BY d.updatedAt DESC""")
    fun observeRecoverableDrafts(): Flow<List<RecoverableDraft>>
    @Query("UPDATE edit_drafts SET workingRevisionId = :revision, generation = generation + 1, updatedAt = :now WHERE pageId = :page AND token = :token AND generation = :expected")
    suspend fun advanceDraft(page: String, token: String, expected: Long, revision: String, now: Long): Int
    @Query("DELETE FROM edit_drafts WHERE pageId = :page AND token = :token AND generation = :expected")
    suspend fun deleteDraft(page: String, token: String, expected: Long): Int
    @Query("UPDATE page_heads SET revisionId = :revision, generation = generation + 1 WHERE pageId = :page AND generation = :expected")
    suspend fun advanceHead(page: String, expected: Long, revision: String): Int
    @Query("UPDATE documents SET modifiedAt = :now WHERE id = :id") suspend fun touch(id: String, now: Long)
    @Query("UPDATE documents SET name = :name, modifiedAt = :now WHERE id = :id")
    suspend fun rename(id: String, name: String, now: Long): Int
    @Query("SELECT COUNT(*) FROM pages WHERE documentId = :id")
    suspend fun countPages(id: String): Int
    @Query("SELECT * FROM pages WHERE documentId = :id ORDER BY position")
    suspend fun pages(id: String): List<PageRow>
    @Query("UPDATE pages SET position = :position WHERE id = :id")
    suspend fun setPosition(id: String, position: Int)
    @Query("DELETE FROM edit_drafts WHERE pageId = :pageId") suspend fun removeDraft(pageId: String)
    @Query("DELETE FROM page_heads WHERE pageId = :pageId") suspend fun removeHead(pageId: String)
    @Query("DELETE FROM edit_revisions WHERE pageId = :pageId") suspend fun removeRevisions(pageId: String)
    @Query("DELETE FROM masks WHERE geometryId IN (SELECT id FROM geometry WHERE pageId = :pageId)") suspend fun removeMasks(pageId: String)
    @Query("DELETE FROM restorations WHERE geometryId IN (SELECT id FROM geometry WHERE pageId = :pageId)") suspend fun removeRestorations(pageId: String)
    @Query("DELETE FROM adjustments WHERE pageId = :pageId") suspend fun removeAdjustments(pageId: String)
    @Query("DELETE FROM geometry WHERE pageId = :pageId") suspend fun removeGeometry(pageId: String)
    @Query("DELETE FROM pages WHERE id = :pageId") suspend fun removePage(pageId: String): Int
    @Query("DELETE FROM documents WHERE id = :documentId") suspend fun removeDocument(documentId: String): Int
    @Query("UPDATE documents SET draft = 0, modifiedAt = :now WHERE id = :id")
    suspend fun finishDocument(id: String, now: Long): Int
}

@Dao
internal interface ModelPackageDao {
    @Insert suspend fun insert(row: ModelPackageRow)
    @Query("SELECT * FROM model_packages ORDER BY isDefault DESC, installedAt DESC, id")
    fun observeAll(): Flow<List<ModelPackageRow>>
    @Query("SELECT * FROM model_packages ORDER BY isDefault DESC, installedAt DESC, id")
    suspend fun all(): List<ModelPackageRow>
    @Query("SELECT * FROM model_packages WHERE id = :id")
    suspend fun get(id: String): ModelPackageRow?
    @Query("SELECT * FROM model_packages WHERE sha256 = :sha256 ORDER BY isDefault DESC, installedAt DESC LIMIT 1")
    suspend fun bySha256(sha256: String): ModelPackageRow?
    @Query("SELECT * FROM model_packages WHERE sha256 = :sha256 AND tile = :tile LIMIT 1")
    suspend fun bySha256AndTile(sha256: String, tile: Int): ModelPackageRow?
    @Query("SELECT * FROM model_packages WHERE isDefault = 1 LIMIT 1")
    suspend fun defaultModel(): ModelPackageRow?
    @Query("UPDATE model_packages SET isDefault = 0 WHERE isDefault = 1")
    suspend fun clearDefault()
    @Query("UPDATE model_packages SET isDefault = 1 WHERE id = :id")
    suspend fun markDefault(id: String): Int
    @Query("UPDATE model_packages SET supportsHtp = :supportsHtp WHERE id = :id")
    suspend fun updateSupportsHtp(id: String, supportsHtp: Boolean): Int
    @Query("UPDATE model_packages SET supportsHtp = 1 WHERE source = 'LOCAL_IMPORT' AND supportsHtp = 0")
    suspend fun enableHtpForLocalImports(): Int
    @Query("DELETE FROM model_packages WHERE id = :id")
    suspend fun delete(id: String): Int
}

@Dao
internal interface ProcessingJobDao {
    @Insert suspend fun insertJob(row: ProcessingJobRow)
    @Insert suspend fun insertItems(rows: List<ProcessingJobItemRow>)

    @Query("SELECT * FROM processing_jobs ORDER BY updatedAt DESC, id")
    fun observeJobs(): Flow<List<ProcessingJobRow>>

    @Query("SELECT * FROM processing_jobs WHERE id = :jobId")
    fun observeJob(jobId: String): Flow<ProcessingJobRow?>

    @Query("SELECT * FROM processing_jobs WHERE status IN ('RUNNING', 'QUEUED', 'PAUSED_INTERRUPTED', 'PARTIAL_FAILED', 'FAILED') ORDER BY updatedAt DESC, id")
    fun observeActiveOrInterruptedJobs(): Flow<List<ProcessingJobRow>>

    @Query("SELECT * FROM processing_jobs WHERE id = :jobId")
    suspend fun getJob(jobId: String): ProcessingJobRow?

    @Query("SELECT * FROM processing_jobs WHERE status IN ('RUNNING', 'QUEUED') ORDER BY updatedAt DESC")
    suspend fun activeJobs(): List<ProcessingJobRow>

    @Query("SELECT * FROM processing_jobs WHERE documentId = :documentId AND status IN ('RUNNING', 'QUEUED')")
    suspend fun activeJobsForDocument(documentId: String): List<ProcessingJobRow>

    @Query("SELECT DISTINCT jobId FROM processing_job_items WHERE pageId IN (:pageIds)")
    suspend fun jobIdsForPages(pageIds: Set<String>): List<String>

    @Query("SELECT COUNT(*) FROM processing_job_items WHERE expectedHeadRevisionId = :revisionId AND status IN ('PENDING', 'RUNNING')")
    suspend fun countActiveItemsReferencingRevision(revisionId: String): Int

    @Query("SELECT * FROM processing_job_items WHERE jobId = :jobId ORDER BY position")
    fun observeItems(jobId: String): Flow<List<ProcessingJobItemRow>>

    @Query("SELECT * FROM processing_job_items WHERE jobId = :jobId ORDER BY position")
    suspend fun items(jobId: String): List<ProcessingJobItemRow>

    @Query("SELECT * FROM processing_job_items WHERE id = :itemId")
    suspend fun getItem(itemId: String): ProcessingJobItemRow?

    @Query("UPDATE processing_jobs SET status = :status, completedItems = :completedItems, failedItems = :failedItems, updatedAt = :updatedAt, errorMessage = :errorMessage WHERE id = :jobId")
    suspend fun updateJob(
        jobId: String,
        status: String,
        completedItems: Int,
        failedItems: Int,
        updatedAt: Long,
        errorMessage: String?
    ): Int

    @Query("UPDATE processing_jobs SET status = :status, totalItems = :totalItems, completedItems = :completedItems, failedItems = :failedItems, updatedAt = :updatedAt WHERE id = :jobId")
    suspend fun updateJobSummary(
        jobId: String,
        status: String,
        totalItems: Int,
        completedItems: Int,
        failedItems: Int,
        updatedAt: Long
    ): Int

    @Query("UPDATE processing_job_items SET status = :status, outputRestorationId = :outputRestorationId, actualBackend = :actualBackend, errorMessage = :errorMessage, updatedAt = :updatedAt WHERE id = :itemId")
    suspend fun updateItem(
        itemId: String,
        status: String,
        outputRestorationId: String?,
        actualBackend: String?,
        errorMessage: String?,
        updatedAt: Long
    ): Int

    @Query("UPDATE processing_job_items SET status = 'PENDING', errorMessage = NULL, updatedAt = :updatedAt WHERE jobId = :jobId AND status = 'RUNNING'")
    suspend fun resetRunningItemsToPending(jobId: String, updatedAt: Long): Int

    @Query("UPDATE processing_job_items SET expectedHeadRevisionId = :revisionId, expectedHeadGeneration = :generation, expectedGeometryId = :geometryId, status = 'PENDING', errorMessage = NULL, updatedAt = :updatedAt WHERE id = :itemId")
    suspend fun resetItemForRetry(
        itemId: String,
        revisionId: String,
        generation: Long,
        geometryId: String,
        updatedAt: Long
    ): Int

    @Query("UPDATE processing_job_items SET status = 'CANCELLED', updatedAt = :updatedAt WHERE jobId = :jobId AND status IN ('PENDING', 'RUNNING')")
    suspend fun cancelRemainingItems(jobId: String, updatedAt: Long): Int

    @Query("DELETE FROM processing_jobs WHERE id = :jobId")
    suspend fun deleteJob(jobId: String): Int

    @Query("DELETE FROM processing_jobs WHERE documentId = :documentId AND status NOT IN ('RUNNING', 'QUEUED')")
    suspend fun deleteInactiveJobsForDocument(documentId: String): Int

    @Query("DELETE FROM processing_job_items WHERE pageId = :pageId AND status NOT IN ('RUNNING')")
    suspend fun deleteInactiveItemsForPage(pageId: String): Int
}

@Database(entities = [
    AssetRow::class, DocumentRow::class, PageRow::class, GeometryRow::class,
    RestorationRow::class, MaskRow::class, AdjustmentRow::class,
    EditRevisionRow::class, PageHeadRow::class, EditDraftRow::class, PendingImportRow::class,
    ModelPackageRow::class, ProcessingJobRow::class, ProcessingJobItemRow::class
], version = 6, exportSchema = true)
abstract class ScanDatabase : RoomDatabase() {
    internal abstract fun assets(): AssetDao
    internal abstract fun documents(): DocumentDao
    internal abstract fun imports(): ImportDao
    internal abstract fun models(): ModelPackageDao
    internal abstract fun jobs(): ProcessingJobDao

    companion object {
        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `pending_imports` (`assetId` TEXT NOT NULL, `documentId` TEXT NOT NULL, `dpi` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `error` TEXT, PRIMARY KEY(`assetId`), FOREIGN KEY(`assetId`) REFERENCES `assets`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION, FOREIGN KEY(`documentId`) REFERENCES `documents`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_imports_documentId` ON `pending_imports` (`documentId`)")
            }
        }
        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `model_packages` (`id` TEXT NOT NULL, `displayName` TEXT NOT NULL, `version` TEXT NOT NULL, `sha256` TEXT NOT NULL, `fileName` TEXT NOT NULL, `byteCount` INTEGER NOT NULL, `tile` INTEGER NOT NULL, `format` TEXT NOT NULL, `precision` TEXT NOT NULL, `source` TEXT NOT NULL, `licenseSummary` TEXT NOT NULL, `supportsHtp` INTEGER NOT NULL, `isDefault` INTEGER NOT NULL, `installedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_model_packages_sha256_tile` ON `model_packages` (`sha256`, `tile`)"
                )
            }
        }
        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `processing_jobs` (`id` TEXT NOT NULL, `documentId` TEXT NOT NULL, `documentName` TEXT NOT NULL, `modelId` TEXT NOT NULL, `modelName` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `modelSha256` TEXT NOT NULL, `backend` TEXT NOT NULL, `serializedParameters` TEXT NOT NULL, `status` TEXT NOT NULL, `totalItems` INTEGER NOT NULL, `completedItems` INTEGER NOT NULL, `failedItems` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `errorMessage` TEXT, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_processing_jobs_documentId` ON `processing_jobs` (`documentId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_processing_jobs_status` ON `processing_jobs` (`status`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `processing_job_items` (`id` TEXT NOT NULL, `jobId` TEXT NOT NULL, `pageId` TEXT NOT NULL, `position` INTEGER NOT NULL, `pageNumber` INTEGER NOT NULL, `expectedHeadRevisionId` TEXT NOT NULL, `expectedHeadGeneration` INTEGER NOT NULL, `expectedGeometryId` TEXT NOT NULL, `status` TEXT NOT NULL, `outputRestorationId` TEXT, `actualBackend` TEXT, `errorMessage` TEXT, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`jobId`) REFERENCES `processing_jobs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_processing_job_items_jobId` ON `processing_job_items` (`jobId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_processing_job_items_pageId` ON `processing_job_items` (`pageId`)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_processing_job_items_jobId_position` ON `processing_job_items` (`jobId`, `position`)"
                )
            }
        }
        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE restorations ADD COLUMN binaryReferenceAssetId TEXT REFERENCES assets(id)")
                db.execSQL("CREATE INDEX index_restorations_binaryReferenceAssetId ON restorations (binaryReferenceAssetId)")
                db.execSQL("ALTER TABLE restorations ADD COLUMN whiteBackground INTEGER")
                db.execSQL("ALTER TABLE masks ADD COLUMN strokesJson TEXT")
            }
        }
        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE restorations ADD COLUMN rgbReferenceAssetId TEXT REFERENCES assets(id)")
                db.execSQL("CREATE INDEX index_restorations_rgbReferenceAssetId ON restorations (rgbReferenceAssetId)")
            }
        }
        internal fun open(context: Context): ScanDatabase =
            Room.databaseBuilder(context.applicationContext, ScanDatabase::class.java, "kitsunescan.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .build() // Never silently fall back to destructive migrations.
    }
}
